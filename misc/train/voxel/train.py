"""Train the voxel generator in two stages: 1) VQ-VAE, 2) masked transformer on the frozen VQ-VAE's codes.

  python train.py --smoke                 # a few steps of both stages on CPU with a tiny model (checks the code runs)
  python train.py --estimate              # parameter counts, measured GPU memory and step time, expected epoch time
  python train.py --stage vq              # real training, stage 1 (unload LM Studio's model first)
  python train.py --stage tf              # stage 2, needs runs/<name>/vqvae.pt
Checkpoints, metrics_vq.csv, metrics_tf.csv and the config used go to train.out_dir. Metrics are measured, never filled in by hand.
"""
import argparse
import copy
import csv
import json
import os
import time

import sys

import numpy as np
import torch

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))  # python -I leaves the script folder off the path

from data import VoxelSamples, torch_dataset
from model import VQVAE, MaskGIT, count_params

HERE = os.path.dirname(os.path.abspath(__file__))


def load_cfg(path):
    with open(path, encoding="utf-8") as f:
        return json.load(f)


def smoke_cfg(cfg):
    c = copy.deepcopy(cfg)
    c["vqvae"].update(channels=[16, 16, 32], res_blocks=1, codebook_size=64, code_dim=16)
    c["transformer"].update(d_model=64, layers=2, heads=4, decode_steps=4)
    c["train"].update(batch_vq=2, batch_tf=2, amp=False, out_dir="runs/smoke")
    return c


def loader(samples, batch, shuffle, workers):
    """Training batches follow the per-source sampling weights (data.source_weights); evaluation reads every sample once."""
    if shuffle and len(samples.weights) and not np.allclose(samples.weights, samples.weights[0]):
        sampler = torch.utils.data.WeightedRandomSampler(torch.from_numpy(samples.weights), num_samples=len(samples), replacement=True)
        return torch.utils.data.DataLoader(torch_dataset(samples), batch_size=batch, sampler=sampler, num_workers=workers, drop_last=True)
    return torch.utils.data.DataLoader(torch_dataset(samples), batch_size=batch, shuffle=shuffle, num_workers=workers, drop_last=shuffle)


def log_row(path, row):
    new = not os.path.exists(path)
    with open(path, "a", newline="", encoding="utf-8") as f:
        w = csv.DictWriter(f, fieldnames=list(row.keys()))
        if new:
            w.writeheader()
        w.writerow(row)


def mean_stats(stats):
    return {k: float(np.mean([s[k] for s in stats])) for k in stats[0]} if stats else {}


class BestKeeper:
    """Keeps the checkpoint with the lowest held-out score (sum of the train.select_<stage> test metrics) as <name>.pt,
    the latest epoch as <name>_last.pt, and stops early after train.early_stop_patience epochs without improvement (0 = never)."""

    def __init__(self, cfg, stage, out, name):
        t = cfg["train"]
        self.keys = t.get(f"select_{stage}", [])
        self.patience = t.get("early_stop_patience", 0)
        self.best, self.best_epoch, self.bad = None, 0, 0
        self.best_path, self.last_path = os.path.join(out, name + ".pt"), os.path.join(out, name + "_last.pt")
        self.cfg, self.best_state = cfg, None

    def update(self, epoch, row, model):
        """Adds score/is_best to row and saves checkpoints. Returns True when training should stop."""
        # a key with a leading "-" is a score to maximise (an accuracy), the others are minimised (losses)
        score = sum(-row[f"test_{k[1:]}"] if k.startswith("-") else row[f"test_{k}"] for k in self.keys) if self.keys else -epoch
        improved = self.best is None or score < self.best - 1e-4
        row["select_score"], row["is_best"] = round(score, 4), int(improved)
        state = {"cfg": self.cfg, "model": model.state_dict(), "epoch": epoch, "select_score": score}
        torch.save(state, self.last_path)
        if improved:
            self.best, self.best_epoch, self.bad = score, epoch, 0
            torch.save(state, self.best_path)
            self.best_state = {k: v.detach().cpu().clone() for k, v in model.state_dict().items()}
        else:
            self.bad += 1
        return bool(self.patience) and self.bad >= self.patience

    def finish(self, model, stage):
        print(f"[{stage}] best epoch {self.best_epoch}, select_score {self.best:.4f} ({' + '.join(('minus test_' + k[1:]) if k.startswith('-') else 'test_' + k for k in self.keys)})")
        if self.best_state is not None:
            model.load_state_dict(self.best_state)


def fixed_seed_eval(fn, seed=12345):
    """Runs fn with a fixed RNG seed (stable test scores for random masking), then restores the RNG state."""
    cpu = torch.get_rng_state()
    cuda = torch.cuda.get_rng_state_all() if torch.cuda.is_available() else None
    torch.manual_seed(seed)
    try:
        return fn()
    finally:
        torch.set_rng_state(cpu)
        if cuda is not None:
            torch.cuda.set_rng_state_all(cuda)


def train_vq(cfg, dev, train, test, out, max_steps=0, max_minutes=0):
    model = VQVAE(cfg).to(dev)
    t = cfg["train"]
    opt = torch.optim.AdamW(model.parameters(), lr=t["lr_vq"], weight_decay=t["weight_decay"])
    scaler = torch.amp.GradScaler(enabled=t["amp"] and dev.type == "cuda")
    keeper = BestKeeper(cfg, "vq", out, "vqvae")
    steps = 0
    start = time.time()
    for epoch in range(1, t["epochs_vq"] + 1):
        model.train()
        tr, t0 = [], time.time()
        for grid, _, _ in loader(train, t["batch_vq"], True, t["workers"]):
            grid = grid.to(dev)
            with torch.autocast(dev.type, dtype=torch.bfloat16, enabled=t["amp"] and dev.type == "cuda"):
                loss, st = model.loss(grid)
            opt.zero_grad(set_to_none=True)
            scaler.scale(loss).backward()
            scaler.step(opt)
            scaler.update()
            tr.append(st)
            steps += 1
            if max_steps and steps >= max_steps:
                break
        model.eval()
        te = []
        with torch.no_grad():
            for grid, _, _ in loader(test, t["batch_vq"], False, 0):
                te.append(model.loss(grid.to(dev))[1])
        row = {"stage": "vq", "epoch": epoch, "seconds": round(time.time() - t0, 1),
               **{f"train_{k}": round(v, 4) for k, v in mean_stats(tr).items()}, **{f"test_{k}": round(v, 4) for k, v in mean_stats(te).items()}}
        stop = keeper.update(epoch, row, model)
        print(row)
        log_row(os.path.join(out, "metrics_vq.csv"), row)
        if stop:
            print(f"[vq] early stop: no improvement for {keeper.patience} epochs")
            break
        if max_minutes and time.time() - start > max_minutes * 60:
            print(f"[vq] time limit: {max_minutes} min reached after epoch {epoch}")
            break
        if max_steps and steps >= max_steps:
            break
    keeper.finish(model, "vq")
    return model


@torch.no_grad()
def encode_all(vq, samples, dev, batch):
    vq.eval()
    codes = []
    for grid, _, _ in loader(samples, batch, False, 0):
        codes.append(vq.encode(grid.to(dev)).cpu())
    return torch.cat(codes) if codes else torch.zeros(0, dtype=torch.long)


def train_tf(cfg, dev, vq, train, test, out, max_steps=0, max_minutes=0):
    t = cfg["train"]
    tr_codes, te_codes = encode_all(vq, train, dev, t["batch_vq"]), encode_all(vq, test, dev, t["batch_vq"])
    tr_set = torch.utils.data.TensorDataset(tr_codes, torch.from_numpy(train.text), torch.from_numpy(train.size))
    te_set = torch.utils.data.TensorDataset(te_codes, torch.from_numpy(test.text), torch.from_numpy(test.size))
    model = MaskGIT(cfg).to(dev)
    opt = torch.optim.AdamW(model.parameters(), lr=t["lr_tf"], weight_decay=t["weight_decay"])
    keeper = BestKeeper(cfg, "tf", out, "maskgit")
    steps = 0
    start = time.time()
    for epoch in range(1, t["epochs_tf"] + 1):
        model.train()
        tr, t0 = [], time.time()
        for codes, text, size in torch.utils.data.DataLoader(tr_set, batch_size=t["batch_tf"], shuffle=True, drop_last=len(tr_set) > t["batch_tf"]):
            with torch.autocast(dev.type, dtype=torch.bfloat16, enabled=t["amp"] and dev.type == "cuda"):
                loss, st = model.loss(codes.to(dev), text.to(dev), size.to(dev))
            opt.zero_grad(set_to_none=True)
            loss.backward()
            torch.nn.utils.clip_grad_norm_(model.parameters(), 1.0)
            opt.step()
            tr.append(st)
            steps += 1
            if max_steps and steps >= max_steps:
                break
        model.eval()
        def evaluate():  # same masks every epoch, so test scores are comparable
            res = []
            with torch.no_grad():
                for codes, text, size in torch.utils.data.DataLoader(te_set, batch_size=t["batch_tf"]):
                    res.append(model.loss(codes.to(dev), text.to(dev), size.to(dev), cond_dropout=0)[1])
            return res
        te = fixed_seed_eval(evaluate)
        row = {"stage": "tf", "epoch": epoch, "seconds": round(time.time() - t0, 1),
               **{f"train_{k}": round(v, 4) for k, v in mean_stats(tr).items()}, **{f"test_{k}": round(v, 4) for k, v in mean_stats(te).items()}}
        stop = keeper.update(epoch, row, model)
        print(row)
        log_row(os.path.join(out, "metrics_tf.csv"), row)
        if stop:
            print(f"[tf] early stop: no improvement for {keeper.patience} epochs")
            break
        if max_minutes and time.time() - start > max_minutes * 60:
            print(f"[tf] time limit: {max_minutes} min reached after epoch {epoch}")
            break
        if max_steps and steps >= max_steps:
            break
    keeper.finish(model, "tf")
    return model


def estimate(cfg, train):
    """Measures parameters, peak GPU memory and step time with the real config; extrapolates epoch time."""
    vq, tf = VQVAE(cfg), MaskGIT(cfg)
    print(f"VQ-VAE parameters: {count_params(vq) / 1e6:.2f} M, transformer parameters: {count_params(tf) / 1e6:.2f} M, "
          f"total {(count_params(vq) + count_params(tf)) / 1e6:.2f} M")
    if not torch.cuda.is_available():
        print("No CUDA device: GPU memory and step time not measured.")
        return
    dev = torch.device("cuda")
    t = cfg["train"]
    n = len(train)
    print(f"Training samples: {n}; GPU: {torch.cuda.get_device_name(0)}, free {torch.cuda.mem_get_info()[0] / 2**30:.1f} GiB")
    g = cfg["data"]["grid"]
    for name, model, batch in (("vq", vq, t["batch_vq"]), ("tf", tf, t["batch_tf"])):
        model.to(dev).train()
        opt = torch.optim.AdamW(model.parameters(), lr=1e-4)
        torch.cuda.reset_peak_memory_stats()
        times = []
        for i in range(8):
            if name == "vq":
                grid = torch.from_numpy(train.grids[np.random.randint(0, n, batch)].astype(np.int64)).to(dev)
            else:
                codes = torch.randint(0, cfg["vqvae"]["codebook_size"], (batch, g // 4, g // 4, g // 4), device=dev)
                text = torch.from_numpy(train.text[np.random.randint(0, n, batch)]).to(dev)
                size = torch.from_numpy(train.size[np.random.randint(0, n, batch)]).to(dev)
            torch.cuda.synchronize()
            t0 = time.time()
            with torch.autocast("cuda", dtype=torch.bfloat16, enabled=t["amp"]):
                loss = model.loss(grid)[0] if name == "vq" else model.loss(codes, text, size)[0]
            opt.zero_grad()
            loss.backward()
            opt.step()
            torch.cuda.synchronize()
            if i >= 2:  # skip warm-up steps
                times.append(time.time() - t0)
        step = float(np.median(times))
        per_epoch = max(1, n // batch)
        epochs = t["epochs_vq"] if name == "vq" else t["epochs_tf"]
        print(f"[{name}] batch {batch}: peak GPU memory {torch.cuda.max_memory_allocated() / 2**30:.2f} GiB, step {step * 1000:.0f} ms, "
              f"{per_epoch} steps/epoch -> {per_epoch * step:.1f} s/epoch, {epochs} epochs -> {epochs * per_epoch * step / 60:.1f} min")
        model.cpu()
        del opt
        torch.cuda.empty_cache()


def main():
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--config", default=os.path.join(HERE, "config.json"))
    p.add_argument("--stage", choices=["vq", "tf", "both"], default="both")
    p.add_argument("--smoke", action="store_true", help="tiny model, CPU, a few steps of each stage")
    p.add_argument("--estimate", action="store_true", help="measure params, GPU memory and step time, then stop")
    p.add_argument("--voxels", default="", help="override data.voxels_dir")
    p.add_argument("--max-minutes-vq", type=float, default=0, help="stop the stage after the epoch that passes this (0 = no limit)")
    p.add_argument("--max-minutes-tf", type=float, default=0, help="stop the stage after the epoch that passes this (0 = no limit)")
    args = p.parse_args()

    cfg = load_cfg(args.config)
    if args.voxels:
        cfg["data"]["voxels_dir"] = os.path.abspath(args.voxels)
    if args.smoke:
        cfg = smoke_cfg(cfg)
    torch.manual_seed(cfg["train"]["seed"])
    np.random.seed(cfg["train"]["seed"])

    limit = 16 if args.smoke else 0
    train = VoxelSamples(cfg, "train", limit=limit)
    test = VoxelSamples(cfg, "test", limit=limit // 2)
    print("train:", train.summary())
    print("test: ", test.summary())
    if args.estimate:
        estimate(cfg, train)
        return

    dev = torch.device("cpu" if args.smoke or not torch.cuda.is_available() else "cuda")
    out = os.path.join(HERE, cfg["train"]["out_dir"])
    os.makedirs(out, exist_ok=True)
    with open(os.path.join(out, "config.json"), "w", encoding="utf-8") as f:
        json.dump(cfg, f, indent=2)
    max_steps = 3 if args.smoke else 0
    vq = None
    if args.stage in ("vq", "both"):
        vq = train_vq(cfg, dev, train, test, out, max_steps, args.max_minutes_vq)
    if args.stage in ("tf", "both"):
        if vq is None:
            vq = VQVAE(cfg).to(dev)
            vq.load_state_dict(torch.load(os.path.join(out, "vqvae.pt"), map_location=dev)["model"])
        tf = train_tf(cfg, dev, vq, train, test, out, max_steps, args.max_minutes_tf)
        if args.smoke:
            ids = tf.generate(torch.from_numpy(train.text[:1]).to(dev), torch.from_numpy(train.size[:1]).to(dev))
            shape_logits = vq.decode_codes(ids)[0]
            print(f"smoke generate: codes {tuple(ids.shape)}, decoded grid {tuple(shape_logits.argmax(1).shape)}, "
                  f"filled voxels {(shape_logits.argmax(1) != 0).sum().item()}")
    print("done:", out)


if __name__ == "__main__":
    main()
