"""Voxel generator (roadmap Phase C): a 3D VQ-VAE (32^3 grid -> 8^3 codes) and a MaskGIT-style masked transformer
that generates the 512 codes in parallel steps, conditioned on hashed prompt/tag words and the target size.

Input grids are [B, 3, G, G, G] class ids (shape, orient, slot). The decoder predicts all three channels per voxel.
"""
import math

import torch
import torch.nn as nn
import torch.nn.functional as F


# ------------------------------------------------------------------ VQ-VAE

class ResBlock3d(nn.Module):
    def __init__(self, c):
        super().__init__()
        self.net = nn.Sequential(nn.GroupNorm(8, c), nn.SiLU(), nn.Conv3d(c, c, 3, padding=1), nn.GroupNorm(8, c), nn.SiLU(), nn.Conv3d(c, c, 3, padding=1))

    def forward(self, x):
        return x + self.net(x)


class EMAQuantizer(nn.Module):
    """Vector quantiser with an exponential-moving-average codebook (no codebook loss) and dead-code restarts."""

    def __init__(self, n, dim, decay=0.99, eps=1e-5):
        super().__init__()
        self.n, self.dim, self.decay, self.eps = n, dim, decay, eps
        embed = torch.randn(n, dim) * 0.1
        self.register_buffer("embed", embed)
        self.register_buffer("cluster_size", torch.zeros(n))
        self.register_buffer("embed_avg", embed.clone())

    def codes(self, z):
        """z [B, D, d, d, d] -> code ids [B, d, d, d]."""
        flat = z.permute(0, 2, 3, 4, 1).reshape(-1, self.dim)
        dist = flat.pow(2).sum(1, keepdim=True) - 2 * flat @ self.embed.t() + self.embed.pow(2).sum(1)[None]
        return dist.argmin(1).view(z.shape[0], *z.shape[2:])

    def lookup(self, ids):
        """code ids [B, d, d, d] -> [B, D, d, d, d]."""
        return F.embedding(ids, self.embed).permute(0, 4, 1, 2, 3).contiguous()

    def forward(self, z):
        ids = self.codes(z)
        q = self.lookup(ids)
        if self.training:
            with torch.no_grad():
                flat = z.permute(0, 2, 3, 4, 1).reshape(-1, self.dim).float()
                onehot = F.one_hot(ids.view(-1), self.n).float()
                self.cluster_size.mul_(self.decay).add_(onehot.sum(0), alpha=1 - self.decay)
                self.embed_avg.mul_(self.decay).add_(onehot.t() @ flat, alpha=1 - self.decay)
                total = self.cluster_size.sum()
                size = (self.cluster_size + self.eps) / (total + self.n * self.eps) * total
                self.embed.copy_(self.embed_avg / size[:, None])
                # restart codes that are hardly used with random encoder outputs
                dead = self.cluster_size < 1e-3
                if dead.any():
                    pick = flat[torch.randint(0, flat.shape[0], (int(dead.sum()),), device=flat.device)]
                    self.embed[dead] = pick
                    self.embed_avg[dead] = pick
                    self.cluster_size[dead] = 1.0
        commit = F.mse_loss(z, q.detach())
        q = z + (q - z).detach()  # straight-through
        return q, ids, commit


class VQVAE(nn.Module):
    def __init__(self, cfg):
        super().__init__()
        d, v = cfg["data"], cfg["vqvae"]
        self.cfg = cfg
        self.emb_shape = nn.Embedding(d["shape_classes"], v["embed_shape"])
        self.emb_orient = nn.Embedding(d["orient_classes"], v["embed_orient"])
        self.emb_slot = nn.Embedding(d["slot_classes"], v["embed_slot"])
        self.parts = d.get("part_channel", False)  # fourth channel: part label (quality.PARTS)
        c_in = v["embed_shape"] + v["embed_orient"] + v["embed_slot"]
        if self.parts:
            self.emb_part = nn.Embedding(d["part_classes"], v.get("embed_part", 8))
            c_in += v.get("embed_part", 8)
        # optional extra loss weight per shape class on filled voxels, e.g. {"STAIRS": 3}
        w = torch.ones(d["shape_classes"])
        from quality import S as SHAPE_ID
        for name, k in (v.get("shape_weights") or {}).items():
            w[SHAPE_ID[name]] = k
        self.register_buffer("shape_w", w, persistent=False)
        # optional extra weight on the orientation loss per true shape class, e.g. {"STAIRS": 4}: stair facing/half is
        # what makes roofs and steps read right, but those voxels are a few % of the filled ones
        wo = torch.ones(d["shape_classes"])
        for name, k in (v.get("orient_shape_weights") or {}).items():
            wo[SHAPE_ID[name]] = k
        self.register_buffer("orient_w", wo, persistent=False)
        c1, c2, c3 = v["channels"]
        rb = v["res_blocks"]
        self.encoder = nn.Sequential(
            nn.Conv3d(c_in, c1, 3, padding=1), *[ResBlock3d(c1) for _ in range(rb)],
            nn.Conv3d(c1, c2, 4, stride=2, padding=1), *[ResBlock3d(c2) for _ in range(rb)],  # 32 -> 16
            nn.Conv3d(c2, c3, 4, stride=2, padding=1), *[ResBlock3d(c3) for _ in range(rb)],  # 16 -> 8
            nn.GroupNorm(8, c3), nn.SiLU(), nn.Conv3d(c3, v["code_dim"], 1))
        self.quant = EMAQuantizer(v["codebook_size"], v["code_dim"], v["ema_decay"])
        self.decoder = nn.Sequential(
            nn.Conv3d(v["code_dim"], c3, 3, padding=1), *[ResBlock3d(c3) for _ in range(rb)],
            nn.ConvTranspose3d(c3, c2, 4, stride=2, padding=1), *[ResBlock3d(c2) for _ in range(rb)],  # 8 -> 16
            nn.ConvTranspose3d(c2, c1, 4, stride=2, padding=1), *[ResBlock3d(c1) for _ in range(rb)],  # 16 -> 32
            nn.GroupNorm(8, c1), nn.SiLU())
        self.head_shape = nn.Conv3d(c1, d["shape_classes"], 1)
        self.head_orient = nn.Conv3d(c1, d["orient_classes"], 1)
        self.head_slot = nn.Conv3d(c1, d["slot_classes"], 1)
        if self.parts:
            self.head_part = nn.Conv3d(c1, d["part_classes"], 1)

    def heads(self, h):
        out = (self.head_shape(h), self.head_orient(h), self.head_slot(h))
        return out + (self.head_part(h),) if self.parts else out

    def embed(self, grid):
        e = [self.emb_shape(grid[:, 0]), self.emb_orient(grid[:, 1]), self.emb_slot(grid[:, 2])]
        if self.parts:
            e.append(self.emb_part(grid[:, 3]))
        x = torch.cat(e, dim=-1)
        return x.permute(0, 4, 1, 2, 3).contiguous()

    def encode(self, grid):
        """grid [B, 3, G, G, G] -> code ids [B, d, d, d]."""
        return self.quant.codes(self.encoder(self.embed(grid)))

    def decode_codes(self, ids):
        """code ids [B, d, d, d] -> logits (shape, orient, slot[, part]), each [B, C, G, G, G]."""
        return self.heads(self.decoder(self.quant.lookup(ids)))

    def forward(self, grid):
        q, ids, commit = self.quant(self.encoder(self.embed(grid)))
        return self.heads(self.decoder(q)), ids, commit

    def loss(self, grid):
        logits, ids, commit = self(grid)
        ls, lo, lsl = logits[:3]
        air_w = self.cfg["vqvae"]["air_weight"]
        filled = (grid[:, 0] != 0).float()
        w = (air_w + (1 - air_w) * filled) * self.shape_w[grid[:, 0]]  # air dominates the grid; weight filled voxels (and rare shapes) up
        ce_shape = (F.cross_entropy(ls, grid[:, 0], reduction="none") * w).sum() / w.sum()
        # orientation and slot only matter where there is a block
        denom = filled.sum().clamp(min=1)
        wo = filled * self.orient_w[grid[:, 0]]
        ce_orient = (F.cross_entropy(lo, grid[:, 1], reduction="none") * wo).sum() / wo.sum().clamp(min=1)
        ce_slot = (F.cross_entropy(lsl, grid[:, 2], reduction="none") * filled).sum() / denom
        loss = ce_shape + 0.5 * ce_orient + 0.5 * ce_slot + self.cfg["vqvae"]["commitment"] * commit
        if self.parts:
            ce_part = F.cross_entropy(logits[3], grid[:, 3])
            loss = loss + self.cfg["vqvae"].get("part_weight", 0.5) * ce_part
        with torch.no_grad():
            pred = ls.argmax(1)
            stats = {
                "ce_shape": ce_shape.item(), "ce_orient": ce_orient.item(), "ce_slot": ce_slot.item(), "commit": commit.item(),
                "acc_filled": ((pred == grid[:, 0]).float() * filled).sum().item() / denom.item(),
                "acc_orient": ((lo.argmax(1) == grid[:, 1]).float() * filled).sum().item() / denom.item(),
                "acc_slot": ((lsl.argmax(1) == grid[:, 2]).float() * filled).sum().item() / denom.item(),
                "iou": (((pred != 0) & (grid[:, 0] != 0)).sum() / ((pred != 0) | (grid[:, 0] != 0)).sum().clamp(min=1)).item(),
                "codes_used": ids.unique().numel(),
            }
            st = grid[:, 0] == 1  # stairs: recall and precision, the noisiest class
            stats["stairs_recall"] = ((pred == 1) & st).sum().item() / max(st.sum().item(), 1)
            stats["stairs_precision"] = ((pred == 1) & st).sum().item() / max((pred == 1).sum().item(), 1)
            stats["stairs_orient_acc"] = ((lo.argmax(1) == grid[:, 1]) & st).sum().item() / max(st.sum().item(), 1)
            if self.parts:
                stats["ce_part"] = ce_part.item()
                stats["acc_part"] = (logits[3].argmax(1) == grid[:, 3]).float().mean().item()
        return loss, stats


# ------------------------------------------------------------------ masked transformer (MaskGIT)

class MaskGIT(nn.Module):
    """Predicts masked code ids from the visible ones plus conditioning tokens (hashed words, target size)."""

    def __init__(self, cfg):
        super().__init__()
        d, v, t = cfg["data"], cfg["vqvae"], cfg["transformer"]
        self.cfg = cfg
        self.side = d["grid"] // 4
        self.n_codes = v["codebook_size"]
        self.mask_id = self.n_codes  # extra token
        dm = t["d_model"]
        self.tok = nn.Embedding(self.n_codes + 1, dm)
        self.pos = nn.Parameter(torch.zeros(1, self.side ** 3, dm))
        self.word = nn.Embedding(d["text_buckets"], dm, padding_idx=0)
        self.size_emb = nn.ModuleList([nn.Embedding(d["grid"] + 1, dm) for _ in range(3)])
        self.cond_type = nn.Parameter(torch.zeros(1, 4, dm))  # text, size x, size y, size z
        layer = nn.TransformerEncoderLayer(dm, t["heads"], dm * t["ff_mult"], t["dropout"], activation="gelu", batch_first=True, norm_first=True)
        self.blocks = nn.TransformerEncoder(layer, t["layers"], enable_nested_tensor=False)
        self.norm = nn.LayerNorm(dm)
        self.out = nn.Linear(dm, self.n_codes)
        nn.init.normal_(self.pos, std=0.02)
        nn.init.normal_(self.cond_type, std=0.02)

    def cond_tokens(self, text, size):
        """text [B, T] word ids (0 = pad), size [B, 3] -> [B, T + 3, dm]."""
        words = self.word(text) + self.cond_type[:, 0:1]
        sizes = torch.stack([self.size_emb[i](size[:, i].clamp(0, self.cfg["data"]["grid"])) for i in range(3)], dim=1) + self.cond_type[:, 1:4]
        return torch.cat([words, sizes], dim=1)

    def forward(self, ids, text, size, cond_drop=None):
        """ids [B, L] (mask_id where masked) -> logits [B, L, n_codes]. cond_drop [B] bool zeroes conditioning (for guidance)."""
        x = self.tok(ids) + self.pos
        c = self.cond_tokens(text, size)
        if cond_drop is not None:
            c = c * (~cond_drop).float()[:, None, None]
        pad = torch.cat([text == 0, torch.zeros(text.shape[0], 3 + ids.shape[1], dtype=torch.bool, device=ids.device)], dim=1)
        h = self.blocks(torch.cat([c, x], dim=1), src_key_padding_mask=pad)
        return self.out(self.norm(h[:, c.shape[1]:]))

    def loss(self, codes, text, size, cond_dropout=0.1):
        """codes [B, d, d, d]: mask a cosine-scheduled share of positions, predict them."""
        b = codes.shape[0]
        ids = codes.view(b, -1)
        L = ids.shape[1]
        ratio = torch.cos(torch.rand(b, device=ids.device) * math.pi / 2)  # MaskGIT schedule
        n_mask = (ratio * L).clamp(min=1).long()
        scores = torch.rand(b, L, device=ids.device)
        thresh = scores.sort(dim=1).values.gather(1, (n_mask - 1)[:, None])
        mask = scores <= thresh
        inp = ids.masked_fill(mask, self.mask_id)
        drop = torch.rand(b, device=ids.device) < cond_dropout
        logits = self(inp, text, size, drop)
        loss = F.cross_entropy(logits[mask], ids[mask])
        with torch.no_grad():
            acc = (logits.argmax(-1)[mask] == ids[mask]).float().mean().item()
        return loss, {"ce": loss.item(), "acc_masked": acc}

    @torch.no_grad()
    def generate(self, text, size, steps=None, temperature=1.0, guidance=2.0, generator=None):
        """Iterative parallel decoding: start fully masked, keep the most confident predictions each step."""
        steps = steps or self.cfg["transformer"]["decode_steps"]
        b, L = text.shape[0], self.side ** 3
        ids = torch.full((b, L), self.mask_id, dtype=torch.long, device=text.device)
        for s in range(steps):
            logits = self(ids, text, size)
            if guidance:
                uncond = self(ids, text, size, torch.ones(b, dtype=torch.bool, device=text.device))
                logits = uncond + (1 + guidance) * (logits - uncond)
            probs = F.softmax(logits / max(temperature, 1e-4), dim=-1)
            sample = torch.multinomial(probs.view(-1, self.n_codes), 1, generator=generator).view(b, L)
            conf = probs.gather(-1, sample[..., None]).squeeze(-1)
            masked = ids == self.mask_id
            conf = torch.where(masked, conf, torch.full_like(conf, float("inf")))
            keep_masked = int(L * math.cos(math.pi / 2 * (s + 1) / steps))  # how many stay masked after this step
            ids = torch.where(masked, sample, ids)
            if keep_masked > 0:
                lowest = conf.topk(keep_masked, dim=1, largest=False).indices
                ids.scatter_(1, lowest, self.mask_id)
        return ids.view(b, self.side, self.side, self.side)


def count_params(m):
    return sum(p.numel() for p in m.parameters())
