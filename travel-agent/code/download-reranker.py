"""Download only the pinned ONNX weights and tokenizer. No remote code or Python packages."""
import concurrent.futures
import hashlib
from http.client import HTTPException
from itertools import islice
import os
from pathlib import Path
import argparse
import tempfile
import time
import urllib.request

REVISION = "f131ae72114cb18333648a2ee6b0942849e8ab95"
BASE = "https://huggingface.co/onnx-community/bge-reranker-base-ONNX/resolve/" + REVISION + "/"
ROOT = Path(__file__).resolve().parent / "models" / "bge-reranker-base"
FILES = [
    ("tokenizer.json", 17082798, "14917dd757b81bc44d4af6b028367351702656670c1954e055dabdfcf21593cf"),
    ("onnx/model_int8.onnx", 279252659, "46a1bb4cf46ff1e300d27589d620141fbf04fc0eaf8e7bb6dea5e044475ff387"),
]
BLOCK = 2 * 1024 * 1024


def digest(path):
    h = hashlib.sha256()
    with path.open("rb") as stream:
        for block in iter(lambda: stream.read(BLOCK), b""):
            h.update(block)
    return h.hexdigest()


def install(base, directory, relative, size, sha):
    target = directory / Path(relative).name
    if target.is_file() and target.stat().st_size == size and digest(target) == sha:
        print("已验证", target.name, flush=True)
        return

    def fetch(offset):
        end = min(offset + BLOCK, size) - 1
        for attempt in range(6):
            try:
                req = urllib.request.Request(base + relative, headers={"Range": f"bytes={offset}-{end}"})
                with urllib.request.urlopen(req, timeout=65) as response:
                    expected = f"bytes {offset}-{end}/{size}"
                    if response.status != 206 or response.headers.get("Content-Range") != expected:
                        raise IOError("服务器未返回指定范围")
                    data = response.read(BLOCK + 1)
                    if len(data) != end - offset + 1:
                        raise IOError("下载内容长度不完整")
                    return offset, data
            except (OSError, EOFError, HTTPException, ValueError) as exc:
                if attempt == 5:
                    raise RuntimeError(f"{target.name} 分段 {offset} 下载失败，请检查网络后重试") from exc
                time.sleep(1 + attempt)

    print("下载", target.name, size, "bytes", flush=True)
    with tempfile.TemporaryDirectory(dir=directory) as folder:
        temp = Path(folder) / target.name
        with temp.open("wb") as out, concurrent.futures.ThreadPoolExecutor(6) as pool:
            offsets = iter(range(0, size, BLOCK))
            todo = {pool.submit(fetch, start) for start in islice(offsets, 6)}
            completed = 0
            while todo:
                done, todo = concurrent.futures.wait(todo, return_when=concurrent.futures.FIRST_COMPLETED)
                for task in done:
                    offset, data = task.result()
                    out.seek(offset)
                    out.write(data)
                    completed += len(data)
                    if completed == size or completed // BLOCK % 20 == 0:
                        print(f"{target.name} {completed * 100 // size}%", flush=True)
                    next_offset = next(offsets, None)
                    if next_offset is not None:
                        todo.add(pool.submit(fetch, next_offset))
        if temp.stat().st_size != size or digest(temp) != sha:
            raise RuntimeError(f"{target.name} 校验失败，保留原文件")
        os.replace(temp, target)
    print("SHA-256 校验通过", target.name, flush=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description="校验或安装本地模型文件")
    parser.add_argument("--chat-tokenizer", action="store_true", help="只安装 Qwen3.5-9B 的分词器")
    args = parser.parse_args()
    if args.chat_tokenizer:
        folder = ROOT.parent / "qwen3.5-9b"
        folder.mkdir(parents=True, exist_ok=True)
        rev = "c202236235762e1c871ad0ccb60c8ee5ba337b9a"
        install(f"https://huggingface.co/Qwen/Qwen3.5-9B/resolve/{rev}/", folder, "tokenizer.json",
                12807982, "5f9e4d4901a92b997e463c1f46055088b6cca5ca61a6522d1b9f64c4bb81cb42")
    else:
        ROOT.mkdir(parents=True, exist_ok=True)
        for item in FILES:
            install(BASE, ROOT, *item)
