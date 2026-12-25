#!/usr/bin/env python3
"""
Pack repository source files into a single clean Markdown (.md) or text (.txt) file
for uploading to Google NotebookLM / Notebook.

Usage:
    python pack_for_notebook.py
    python pack_for_notebook.py -o Touch4K_bundle.txt
"""

from __future__ import annotations

import argparse
import datetime
from pathlib import Path

IGNORE_DIRS = {
    ".git",
    "__pycache__",
    ".venv",
    "venv",
    ".gradle",
    "build",
    ".idea",
    "node_modules",
}

IGNORE_EXTS = {
    ".pyc",
    ".pyo",
    ".apk",
    ".aab",
    ".jar",
    ".class",
    ".so",
    ".exe",
    ".dll",
    ".zip",
    ".png",
    ".jpg",
    ".jpeg",
    ".webp",
    ".ico",
    ".pdf",
}

LANG_MAP = {
    ".py": "python",
    ".kt": "kotlin",
    ".kts": "kotlin",
    ".xml": "xml",
    ".yml": "yaml",
    ".yaml": "yaml",
    ".bat": "bat",
    ".html": "html",
    ".css": "css",
    ".js": "javascript",
    ".md": "markdown",
    ".properties": "properties",
    ".pro": "text",
    ".txt": "text",
}


def should_include(path: Path, root: Path, output_path: Path, exclude_web: bool) -> bool:
    if not path.is_file():
        return False
    if path.resolve() == output_path.resolve():
        return False
    if path.name.endswith("_for_notebook.md") or path.name.endswith("_for_notebook.txt"):
        return False
    rel_parts = path.relative_to(root).parts
    if any(part in IGNORE_DIRS for part in rel_parts[:-1]):
        return False
    if path.suffix.lower() in IGNORE_EXTS:
        return False
    if exclude_web and path.relative_to(root).as_posix() == "static/index.html":
        return False
    return True


def build_tree(rel_paths: list[str]) -> str:
    tree: dict = {}
    for p in rel_paths:
        node = tree
        for part in p.split("/"):
            node = node.setdefault(part, {})

    lines: list[str] = []

    def render(node: dict, prefix: str = "") -> None:
        items = sorted(node.items(), key=lambda kv: (len(kv[1]) == 0, kv[0].lower()))
        for idx, (name, children) in enumerate(items):
            last = idx == len(items) - 1
            connector = "└── " if last else "├── "
            lines.append(f"{prefix}{connector}{name}")
            if children:
                render(children, prefix + ("    " if last else "│   "))

    render(tree)
    return "\n".join(lines)


def safe_fence(content: str) -> str:
    fence = "```"
    while fence in content:
        fence += "`"
    return fence


def pack(root: Path, output_path: Path, exclude_web: bool = False) -> tuple[int, int]:
    files = sorted(
        (p for p in root.rglob("*") if should_include(p, root, output_path, exclude_web)),
        key=lambda p: p.relative_to(root).as_posix().lower(),
    )

    rel_paths = [p.relative_to(root).as_posix() for p in files]
    now_str = datetime.datetime.now().strftime("%Y-%m-%d %H:%M:%S")

    sections: list[str] = [
        f"# {root.name} Codebase Bundle (For Google NotebookLM)\n",
        f"- Generated: `{now_str}`",
        f"- Total Files: `{len(files)}`\n",
        "## Directory Structure\n",
        "```text",
        build_tree(rel_paths),
        "```\n",
    ]

    for path, rel in zip(files, rel_paths):
        try:
            text = path.read_text(encoding="utf-8")
        except UnicodeDecodeError:
            continue
        lang = LANG_MAP.get(path.suffix.lower(), "")
        fence = safe_fence(text)
        sections.append(f"## File: `{rel}`\n")
        sections.append(f"{fence}{lang}")
        sections.append(text.rstrip("\n"))
        sections.append(f"{fence}\n")

    bundle = "\n".join(sections) + "\n"
    output_path.write_text(bundle, encoding="utf-8")
    return len(files), len(bundle)


def main() -> None:
    parser = argparse.ArgumentParser(
        description="将项目源码打包为单个 Markdown/TXT 文件，便于上传至 Google NotebookLM"
    )
    parser.add_argument(
        "-d", "--dir", default=".", help="项目根目录（默认当前目录）"
    )
    parser.add_argument(
        "-o",
        "--out",
        default="Touch4K_for_notebook.md",
        help="输出文件名（默认: Touch4K_for_notebook.md，也可改为 .txt）",
    )
    parser.add_argument(
        "--exclude-web",
        action="store_true",
        help="排除旧版浏览器端 static/index.html",
    )
    args = parser.parse_args()

    root = Path(args.dir).resolve()
    output_path = (root / args.out).resolve() if not Path(args.out).is_absolute() else Path(args.out)

    count, chars = pack(root, output_path, exclude_web=args.exclude_web)
    size_kb = output_path.stat().st_size / 1024.0
    print(f"打包完成: {output_path}")
    print(f"共收录 {count} 个文件，约 {chars:,} 字符（{size_kb:.1f} KB），可直接上传至 Google NotebookLM。")


if __name__ == "__main__":
    main()
