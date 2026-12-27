"""Epoch checkpoints shared by the two Colab training jobs."""
import copy
import hashlib
from pathlib import Path

import torch


def fingerprint(paths):
    digest = hashlib.sha256()
    for path in paths:
        path = Path(path)
        digest.update(path.stat().st_size.to_bytes(8, "little"))
        with path.open("rb") as src:
            for block in iter(lambda: src.read(1024*1024), b""):
                digest.update(block)
    return digest.hexdigest()


class TrainingState:
    def __init__(self, folder, args, data_hash, model, optimizer, target=None):
        self.path = folder / "latest.pt"
        self.model, self.optimizer, self.target = model, optimizer, target
        self.signature = {
            k: (str(v) if isinstance(v, Path) else v)
            for k, v in vars(args).items()
            if k not in {"epochs", "dataset", "manifest", "labels", "backbone", "out_dir", "resume"}
        }
        self.signature.update(data_sha256=data_hash, version=1)
        self.epoch, self.best_epoch = 0, 0
        self.best_score, self.best_weights = float("inf"), None
        if args.resume:
            saved = torch.load(args.resume, map_location="cpu", weights_only=True)
            if saved["signature"] != self.signature:
                raise ValueError("Checkpoint belongs to a different dataset or configuration")
            self.epoch, self.best_epoch = saved["epoch"], saved["best_epoch"]
            if self.epoch > args.epochs:
                raise ValueError("--epochs is the desired total number of epochs")
            self.best_score, self.best_weights = saved["best_score"], saved["best_weights"]
            model.load_state_dict(saved["model"])
            optimizer.load_state_dict(saved["optimizer"])
            if target is not None:
                target.load_state_dict(saved["target"])
            torch.set_rng_state(saved["rng"])
            if torch.cuda.is_available() and saved["cuda_rng"] is not None:
                torch.cuda.set_rng_state(saved["cuda_rng"])

    def save(self, epoch, score):
        self.epoch = epoch
        if score < self.best_score:
            self.best_epoch, self.best_score = epoch, score
            self.best_weights = copy.deepcopy(self.model.state_dict())
        if self.best_weights is None:
            raise FloatingPointError("No finite validation checkpoint")
        tmp = self.path.with_suffix(".tmp")
        torch.save({
            "signature": self.signature, "epoch": epoch, "model": self.model.state_dict(),
            "best_epoch": self.best_epoch, "best_score": self.best_score, "best_weights": self.best_weights,
            "target": self.target.state_dict() if self.target is not None else None,
            "optimizer": self.optimizer.state_dict(), "rng": torch.get_rng_state(),
            "cuda_rng": torch.cuda.get_rng_state() if torch.cuda.is_available() else None,
        }, tmp)
        tmp.replace(self.path)
