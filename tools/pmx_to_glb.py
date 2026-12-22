#!/usr/bin/env python3
"""
Batch-convert Genshin Impact official MMD (.pmx / .zip) models to lightweight .glb
using Blender (with mmd_tools installed) and optionally push them to Android via adb.

Usage:
  blender --background --python tools/pmx_to_glb.py -- --input ./mmd_packs --output ./models_glb
  # Optional: push converted .glb files directly to phone drop folder:
  adb push ./models_glb/. /sdcard/Android/data/com.teyvat.companion/files/models3d_drop/
"""

import argparse
import os
import shutil
import sys
import tempfile
import zipfile


def parse_args():
    argv = sys.argv
    if "--" in argv:
        argv = argv[argv.index("--") + 1 :]
    else:
        argv = []
    parser = argparse.ArgumentParser(description="Convert MMD .pmx/.zip to .glb via Blender")
    parser.add_argument("--input", required=True, help="Input file or directory (.pmx or .zip)")
    parser.add_argument("--output", required=True, help="Output directory for .glb files")
    parser.add_argument("--scale", type=float, default=0.08, help="MMD import scale (default 0.08)")
    return parser.parse_args(argv)


def find_pmx_files(root_dir):
    found = []
    for dirpath, _, filenames in os.walk(root_dir):
        for fn in filenames:
            if fn.lower().endswith((".pmx", ".pmd")):
                found.append(os.path.join(dirpath, fn))
    # Prefer largest non-lite mesh
    found.sort(key=lambda p: ("lite" in os.path.basename(p).lower(), -os.path.getsize(p)))
    return found


def convert_single_pmx(pmx_path, out_glb_path, scale=0.08):
    import bpy

    bpy.ops.wm.read_factory_settings(use_empty=True)
    if not hasattr(bpy.ops, "mmd_tools"):
        raise RuntimeError(
            "Blender 尚未安装 mmd_tools 插件。请先安装 blender_mmd_tools "
            "(https://github.com/MMD-Blender/blender_mmd_tools) 并启用后再运行本脚本。"
        )

    bpy.ops.mmd_tools.import_model(
        filepath=pmx_path,
        types={"MESH", "ARMATURE"},
        scale=scale,
        clean_model=True,
        remove_doubles=False,
    )
    os.makedirs(os.path.dirname(out_glb_path), exist_ok=True)
    bpy.ops.export_scene.gltf(
        filepath=out_glb_path,
        export_format="GLB",
        export_texcoords=True,
        export_normals=True,
        export_materials="EXPORT",
        export_image_format="AUTO",
        export_animations=False,
    )
    print(f"[OK] {pmx_path} -> {out_glb_path} ({os.path.getsize(out_glb_path) / 1024:.1f} KB)")


def main():
    args = parse_args()
    in_path = os.path.abspath(args.input)
    out_dir = os.path.abspath(args.output)
    os.makedirs(out_dir, exist_ok=True)

    candidates = []
    if os.path.isfile(in_path):
        candidates.append(in_path)
    else:
        for fn in sorted(os.listdir(in_path)):
            full = os.path.join(in_path, fn)
            if os.path.isfile(full) and fn.lower().endswith((".zip", ".pmx", ".pmd")):
                candidates.append(full)

    if not candidates:
        print(f"No .pmx/.pmd/.zip files found in {in_path}")
        return

    for item in candidates:
        stem = os.path.splitext(os.path.basename(item))[0]
        out_glb = os.path.join(out_dir, f"{stem}.glb")
        if item.lower().endswith(".zip"):
            tmp = tempfile.mkdtemp(prefix="mmd_unzip_")
            try:
                with zipfile.ZipFile(item, "r") as zf:
                    zf.extractall(tmp)
                pmx_list = find_pmx_files(tmp)
                if not pmx_list:
                    print(f"[SKIP] No .pmx inside {item}")
                    continue
                convert_single_pmx(pmx_list[0], out_glb, scale=args.scale)
            finally:
                shutil.rmtree(tmp, ignore_errors=True)
        else:
            convert_single_pmx(item, out_glb, scale=args.scale)


if __name__ == "__main__":
    main()
