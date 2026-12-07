"""Export the trained voxel generator to ONNX and check ONNX Runtime matches PyTorch.

Two graphs, so the mod can run the MaskGIT decoding loop itself (sampling, guidance, re-masking) in Java:
  maskgit_step.onnx  ids [B, L] int64 (mask id = codebook_size), text [B, T] int64, size [B, 3] int64, cond_drop [B] float (1 = drop)
                     -> logits [B, L, codebook_size]
  vq_decoder.onnx    codes [B, d, d, d] int64, shape_bias [shape_classes] float (added to the shape logits) -> shape, orient, slot[, part] [B, G, G, G] int64 (argmax class ids, axes y, z, x;
                     part only for models trained with data.part_channel, labels in generator.json "parts")
plus generator.json (sizes, shape and orientation vocabularies, decode steps, a text-hash check) for the Java side
(builder/gen/VoxelGenerator). --install copies the three files to the mod's config/aibuilder/generator/.

  python export_onnx.py --run runs/voxel-v1 --install ../../../run/config/aibuilder/generator
"""
import argparse
import json
import os
import shutil

import sys

import numpy as np
import torch

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))  # python -I leaves the script folder off the path

import quality
from data import VoxelSamples, text_tokens
from model import VQVAE, MaskGIT

HERE = os.path.dirname(os.path.abspath(__file__))


class Step(torch.nn.Module):
    def __init__(self, tf):
        super().__init__()
        self.tf = tf

    def forward(self, ids, text, size, cond_drop):
        return self.tf(ids, text, size, cond_drop > 0.5)


class Decoder(torch.nn.Module):
    def __init__(self, vq):
        super().__init__()
        self.vq = vq

    def forward(self, codes, shape_bias):
        # shape_bias [shape_classes] is added to the shape logits before argmax (the mod passes -b on STAIRS and SLAB)
        out = list(self.vq.decode_codes(codes))
        out[0] = out[0] + shape_bias.view(1, -1, 1, 1, 1)
        return tuple(t.argmax(1) for t in out)


def main():
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--run", default="runs/voxel-v1")
    p.add_argument("--samples", type=int, default=8)
    p.add_argument("--opset", type=int, default=17)
    p.add_argument("--install", default="", help="copy the exported files to this folder (the mod reads config/aibuilder/generator/)")
    p.add_argument("--voxels", default="", help="voxel data folder for the check samples (default: the run's, or the local default "
                   "when the run was trained elsewhere, e.g. on Vast.ai)")
    args = p.parse_args()
    run = os.path.join(HERE, args.run)
    vq_ck = torch.load(os.path.join(run, "vqvae.pt"), map_location="cpu")
    tf_ck = torch.load(os.path.join(run, "maskgit.pt"), map_location="cpu")
    cfg = vq_ck["cfg"]
    local_default = "../../../run/config/aibuilder/training/voxels"
    if args.voxels:
        cfg["data"]["voxels_dir"] = args.voxels
    elif not os.path.isdir(os.path.join(HERE, cfg["data"]["voxels_dir"])):
        cfg["data"]["voxels_dir"] = local_default  # a cloud run stores its remote path
    vq, tf = VQVAE(cfg).eval(), MaskGIT(cfg).eval()
    vq.load_state_dict(vq_ck["model"])
    tf.load_state_dict(tf_ck["model"])
    step, dec = Step(tf).eval(), Decoder(vq).eval()

    test = VoxelSamples(cfg, "test", limit=args.samples)
    if len(test) == 0:
        test = VoxelSamples(cfg, "train", limit=args.samples)
    grid = torch.from_numpy(test.grids.astype(np.int64))
    text = torch.from_numpy(test.text)
    size = torch.from_numpy(test.size)
    with torch.no_grad():
        codes = vq.encode(grid)
    b, L = codes.shape[0], codes[0].numel()
    ids = codes.view(b, -1).clone()
    ids[:, ::3] = tf.mask_id  # partly masked input, like a decoding step
    drop = torch.zeros(b)

    step_path, dec_path = os.path.join(run, "maskgit_step.onnx"), os.path.join(run, "vq_decoder.onnx")
    torch.onnx.export(step, (ids, text, size, drop), step_path, opset_version=args.opset, dynamo=False,
                      input_names=["ids", "text", "size", "cond_drop"], output_names=["logits"],
                      dynamic_axes={"ids": {0: "b"}, "text": {0: "b"}, "size": {0: "b"}, "cond_drop": {0: "b"}, "logits": {0: "b"}})
    outs = ["shape", "orient", "slot"] + (["part"] if vq.parts else [])
    bias = torch.zeros(cfg["data"]["shape_classes"])
    bias[quality.S["STAIRS"]] = bias[quality.S["SLAB"]] = -1.0  # check with the bias the mod uses by default
    torch.onnx.export(dec, (codes, bias), dec_path, opset_version=args.opset, dynamo=False,
                      input_names=["codes", "shape_bias"], output_names=outs, dynamic_axes={"codes": {0: "b"}, **{k: {0: "b"} for k in outs}})

    import onnxruntime as ort
    so = ort.InferenceSession(step_path, providers=["CPUExecutionProvider"])
    sd = ort.InferenceSession(dec_path, providers=["CPUExecutionProvider"])
    with torch.no_grad():
        ref_logits = step(ids, text, size, drop).numpy()
        ref_dec = [t.numpy() for t in dec(codes, bias)]
    got_logits = so.run(None, {"ids": ids.numpy(), "text": text.numpy(), "size": size.numpy(), "cond_drop": drop.numpy()})[0]
    got_dec = sd.run(None, {"codes": codes.numpy(), "shape_bias": bias.numpy()})
    diff = float(np.abs(ref_logits - got_logits).max())
    argmax_agree = float((ref_logits.argmax(-1) == got_logits.argmax(-1)).mean())
    dec_agree = [float((r == g).mean()) for r, g in zip(ref_dec, got_dec)]
    print(f"maskgit_step: max |logit diff| {diff:.2e}, argmax agreement {argmax_agree:.4%} on {b} samples x {L} positions")
    print("vq_decoder:   agreement " + ", ".join(f"{k} {a:.4%}" for k, a in zip(outs, dec_agree)))

    # vocabularies the decoder needs, from the voxel export the model was trained on
    vdir = cfg["data"]["voxels_dir"]
    if not os.path.isabs(vdir):
        vdir = os.path.normpath(os.path.join(HERE, vdir))
    with open(os.path.join(vdir, "vocab.json"), encoding="utf-8") as f:
        vocab = json.load(f)
    orientations = vocab["orientations"][: cfg["data"]["orient_classes"]]
    check_cond = {"prompt": "build a cozy Japanese sushi shop", "tags": ["house", "feature_doors"]}
    check_tokens = text_tokens(check_cond, cfg["data"]["text_buckets"], cfg["data"]["text_tokens"])
    meta = {
        "grid": cfg["data"]["grid"], "code_side": cfg["data"]["grid"] // 4, "codebook_size": cfg["vqvae"]["codebook_size"],
        "mask_id": tf.mask_id, "text_buckets": cfg["data"]["text_buckets"], "text_tokens": cfg["data"]["text_tokens"],
        "shape_classes": cfg["data"]["shape_classes"], "orient_classes": cfg["data"]["orient_classes"], "slot_classes": cfg["data"]["slot_classes"],
        "decode_steps": cfg["transformer"]["decode_steps"], "axes": "decoder outputs are [b, y, z, x]",
        "text_hash": "1 + crc32(utf-8 word) % (text_buckets - 1), words = [a-z0-9]+ of the lower-cased prompt, then tags, unique, 0 = pad",
        "shapes": vocab["shapes"], "orientations": orientations,
        **({"parts": quality.PARTS} if vq.parts else {}),
        "orientation_note": "orient class ids >= len(orientations) were capped at orient_classes - 1 in training",
        "hash_check": {"prompt": check_cond["prompt"], "extra": check_cond["tags"], "tokens": check_tokens},
        "check": {"max_logit_diff": diff, "argmax_agreement": argmax_agree, "decoder_agreement": dec_agree, "samples": b},
    }
    with open(os.path.join(run, "generator.json"), "w", encoding="utf-8") as f:
        json.dump(meta, f, indent=2)
    print("written:", step_path, dec_path, os.path.join(run, "generator.json"))
    if args.install:
        dest = os.path.abspath(args.install if os.path.isabs(args.install) else os.path.join(HERE, args.install))
        os.makedirs(dest, exist_ok=True)
        for name in ("maskgit_step.onnx", "vq_decoder.onnx", "generator.json"):
            shutil.copy2(os.path.join(run, name), os.path.join(dest, name))
        print("installed to", dest, "(then /aibuild reload in the game)")


if __name__ == "__main__":
    main()
