"""Train the voxel generator on a rented Vast.ai GPU with a hard spending cap, from this laptop.

What it does, in order (every step prints what it does; the instance is always destroyed at the end, even on errors
or Ctrl+C):
  1. checks the vastai CLI and your account balance,
  2. finds the cheapest verified datacenter offer for the GPU under --max-dph and works out how many hours the
     budget buys (--budget, default $10),
  3. rents it, uploads the training code and training/voxels/*.jsonl over SSH (private: nothing is published),
  4. trains (VQ stage, then transformer stage) with time limits that fit the budget,
  5. downloads runs/<out_dir> into misc/train/voxel/runs/ and destroys the instance.
Export and install run here afterwards, like voxel-v1:  python -I export_onnx.py --run runs/voxel-v2-demo --install ...

One-time setup (your key stays on this laptop; Claude never sees it):
  pip install vastai
  vastai set api-key <key from https://cloud.vast.ai/account/>
  vastai create ssh-key "<contents of %USERPROFILE%\\.ssh\\id_ed25519.pub>"   (ssh-keygen -t ed25519 first if you have none)

  python -I cloud_vast.py --config config_v2.json --budget 10            # real run
  python -I cloud_vast.py --config config_v2.json --dry-run              # only shows the offer and the plan
"""
import argparse
import glob
import json
import os
import shlex
import subprocess
import sys
import tarfile
import tempfile
import time

HERE = os.path.dirname(os.path.abspath(__file__))
CODE = ["train.py", "data.py", "model.py", "quality.py"]
IMAGE = "pytorch/pytorch:2.7.1-cuda12.8-cudnn9-runtime"  # CUDA 12.8: needed for RTX 50-series (Blackwell)
SSH_OPTS = ["-o", "StrictHostKeyChecking=accept-new", "-o", "ServerAliveInterval=30", "-o", "ConnectTimeout=20"]


def vast_exe():
    """vastai from PATH, or from the Python environment's Scripts/bin folder (pip install vastai in the conda env)."""
    import shutil
    found = shutil.which("vastai")
    if found:
        return found
    for sub in ("Scripts", "bin"):
        for name in ("vastai.exe", "vastai"):
            c = os.path.join(os.path.dirname(sys.executable), sub, name)
            if os.path.exists(c):
                return c
    sys.exit("vastai CLI not found: pip install vastai")


def vast(*args, raw=True):
    cmd = [vast_exe(), *args] + (["--raw"] if raw else [])
    out = subprocess.run(cmd, capture_output=True, text=True)
    if out.returncode != 0:
        raise RuntimeError(f"{' '.join(cmd)} failed: {out.stderr.strip() or out.stdout.strip()}")
    return json.loads(out.stdout) if raw else out.stdout


def ssh(host, port, command, check=True, capture=False):
    cmd = ["ssh", *SSH_OPTS, "-p", str(port), f"root@{host}", command]
    out = subprocess.run(cmd, capture_output=capture, text=True)
    if check and out.returncode != 0:
        raise RuntimeError(f"ssh command failed ({out.returncode}): {command}\n{out.stderr if capture else ''}")
    return out.stdout if capture else out.returncode


def scp(port, src, dst, recursive=False):
    cmd = ["scp", *SSH_OPTS, "-P", str(port)] + (["-r"] if recursive else []) + [src, dst]
    if subprocess.run(cmd).returncode != 0:
        raise RuntimeError(f"scp failed: {src} -> {dst}")


def main():
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--config", default="config_v2.json")
    p.add_argument("--budget", type=float, default=10.0, help="hard cap in US$ for the whole rental")
    p.add_argument("--gpu", default="RTX_5090")
    p.add_argument("--max-dph", type=float, default=0.9, help="highest $/hour to accept")
    p.add_argument("--disk", type=int, default=40, help="GB of instance disk")
    p.add_argument("--dry-run", action="store_true")
    args = p.parse_args()

    cfg_path = os.path.join(HERE, args.config)
    cfg = json.load(open(cfg_path, encoding="utf-8"))
    out_dir = cfg["train"]["out_dir"]
    vdir = os.path.normpath(os.path.join(HERE, cfg["data"]["voxels_dir"]))
    data_files = sorted(glob.glob(os.path.join(vdir, "*.jsonl"))) + [os.path.join(vdir, "vocab.json")]
    size_mb = sum(os.path.getsize(f) for f in data_files) / 2 ** 20
    print(f"data: {len(data_files)} files, {size_mb:.0f} MB from {vdir}")

    user = vast("show", "user")
    balance = float(user.get("credit", user.get("balance", 0)) or 0)
    print(f"Vast.ai balance: ${balance:.2f}")

    query = (f"gpu_name={args.gpu} num_gpus=1 verified=True datacenter=True rentable=True reliability>0.97 "
             f"disk_space>={args.disk} inet_up>=200 inet_down>=200 dph<={args.max_dph}")
    offers = vast("search", "offers", query, "-o", "dph")
    if not offers:
        sys.exit(f"no offer matches: {query}")
    offer = offers[0]
    dph = float(offer["dph_total"])
    hours = (args.budget * 0.9) / dph  # keep 10% for disk, transfer and the minutes around training
    print(f"offer {offer['id']}: {offer.get('gpu_name')} at ${dph:.3f}/h, {offer.get('geolocation', '?')}, reliability {offer.get('reliability2', offer.get('reliability', '?'))}")
    train_min = hours * 60 - 30  # 30 min for start-up, upload, loading data and download
    vq_min, tf_min = train_min * 0.55, train_min * 0.40
    print(f"budget ${args.budget:.2f} buys {hours:.1f} h; VQ stage up to {vq_min:.0f} min, transformer up to {tf_min:.0f} min")
    if balance < args.budget * 0.5:
        print("warning: balance is low; Vast.ai stops the instance when credit runs out (checkpoints are saved each epoch)")
    if args.dry_run:
        return
    deadline = time.time() + hours * 3600

    res = vast("create", "instance", str(offer["id"]), "--image", IMAGE, "--disk", str(args.disk), "--ssh", "--direct")
    iid = res["new_contract"]
    print(f"rented instance {iid}")
    try:
        # wait for it to boot
        for _ in range(90):
            info = vast("show", "instance", str(iid))
            if info.get("actual_status") == "running" and info.get("ssh_host"):
                break
            time.sleep(10)
        else:
            raise RuntimeError("instance did not start within 15 minutes")
        url = vast("ssh-url", str(iid), raw=False).strip()  # ssh://root@host:port
        host, port = url.split("@")[1].rsplit(":", 1)
        print(f"ssh {host}:{port}")
        for _ in range(30):
            if ssh(host, port, "true", check=False) == 0:
                break
            time.sleep(10)

        # upload code + data as one archive
        with tempfile.TemporaryDirectory() as tmp:
            tar = os.path.join(tmp, "job.tar.gz")
            with tarfile.open(tar, "w:gz") as t:
                for f in CODE:
                    t.add(os.path.join(HERE, f), arcname=f"voxel/{f}")
                t.add(cfg_path, arcname=f"voxel/{os.path.basename(cfg_path)}")
                for f in data_files:
                    t.add(f, arcname=f"voxels/{os.path.basename(f)}")
            print(f"uploading {os.path.getsize(tar) / 2 ** 20:.0f} MB")
            scp(port, tar, f"root@{host}:/workspace/job.tar.gz")
        ssh(host, port, "cd /workspace && tar xzf job.tar.gz && rm job.tar.gz && nvidia-smi --query-gpu=name,memory.total --format=csv")
        run = (f"cd /workspace/voxel && python -I train.py --stage both --config {shlex.quote(os.path.basename(cfg_path))} "
               f"--voxels /workspace/voxels --max-minutes-vq {vq_min:.0f} --max-minutes-tf {tf_min:.0f} > train.log 2>&1; echo $? > DONE")
        ssh(host, port, f"nohup bash -c {shlex.quote(run)} > /dev/null 2>&1 &")
        print("training started; progress every 5 minutes")

        while True:
            time.sleep(300)
            tail = ssh(host, port, "tail -n 2 /workspace/voxel/train.log", check=False, capture=True) or ""
            done = (ssh(host, port, "cat /workspace/voxel/DONE 2>/dev/null", check=False, capture=True) or "").strip()
            left = (deadline - time.time()) / 60
            print(f"[{time.strftime('%H:%M')}] {left:.0f} min of budget left\n{tail.strip()[-600:]}")
            if done:
                print("training finished" if done == "0" else f"training ended with exit code {done}: see train_cloud.log")
                break
            if left < 15:
                print("budget nearly used: stopping and downloading the best checkpoints so far")
                ssh(host, port, "pkill -f train.py", check=False)
                time.sleep(20)
                break

        dest = os.path.join(HERE, "runs")
        os.makedirs(dest, exist_ok=True)
        scp(port, f"root@{host}:/workspace/voxel/{out_dir}", dest, recursive=True)
        scp(port, f"root@{host}:/workspace/voxel/train.log", os.path.join(HERE, out_dir, "train_cloud.log"))
        print(f"downloaded to {os.path.join(HERE, out_dir)}")
    finally:
        print(f"destroying instance {iid}")
        try:
            # -y: the CLI asks for confirmation otherwise, reads EOF and aborts with exit code 0
            vast("destroy", "instance", str(iid), "-y", raw=False)
            for _ in range(12):  # check that it is really gone
                if not any(i.get("id") == iid for i in vast("show", "instances")):
                    break
                time.sleep(10)
            else:
                raise RuntimeError("instance still listed 2 minutes after destroy")
            print(f"instance {iid} destroyed")
        except Exception as e:  # never leave it running silently
            print(f"!!! could not destroy instance {iid}: {e}\n!!! destroy it at https://cloud.vast.ai/instances/ now")
    user = vast("show", "user")
    print(f"Vast.ai balance now: ${float(user.get('credit', user.get('balance', 0)) or 0):.2f}")


if __name__ == "__main__":
    main()
