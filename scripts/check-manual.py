"""离线检查手册的图文、站内锚点与跨页引用，阻止给不同步骤套用同一张图。"""
from hashlib import sha256
from html.parser import HTMLParser
from pathlib import Path
import re
import struct
from urllib.parse import unquote, urlsplit

HELP = Path(__file__).resolve().parents[1] / "services/is3-web/public/help"


class ManualPage(HTMLParser):
    def __init__(self, path):
        super().__init__()
        self.path = path
        self.anchors = set()
        self.images = set()
        self.links = []
        self.feed(path.read_text(encoding="utf-8"))
        self.close()

    def handle_starttag(self, tag, attrs):
        fields = dict(attrs)
        if fields.get("id"):
            self.anchors.add(fields["id"])
        if tag == "img":
            if not fields.get("alt", "").strip() or not fields.get("src"):
                raise ValueError(f"{self.path.name} 的截图缺少说明或文件名")
            if re.search(r"(?<![\w-])P\d{2}\b", fields["alt"]):
                raise ValueError(f"{self.path.name} 的图注应使用菜单名")
            ref = unquote(urlsplit(fields["src"]).path)
            if fields.get("loading") == "lazy":
                with (self.path.parent / ref).open("rb") as file:
                    file.seek(16)
                    width, height = struct.unpack(">II", file.read(8))
                if fields.get("width") != str(width) or fields.get("height") != str(height):
                    raise ValueError(f"{self.path.name} 的延迟加载配图没有预留真实宽高 {ref}")
            self.images.add(ref)
        for key in ("href", "src"):
            if fields.get(key) and "data-download-asset" not in fields:
                self.links.append(fields[key])


def check(root=HELP):
    pages = {p: ManualPage(p) for p in root.glob("*.html")}
    home = pages[root / "index.html"]
    if not {"blueprint-dag", "dag-water", "blueprint-issues", "pump-transfer"} <= home.anchors:
        raise ValueError("缺少蓝图说明、沙田练习、故障处理或泵站回读入口")
    seen = {}
    for file, page in pages.items():
        for link in page.links:
            parts = urlsplit(link)
            if parts.scheme or parts.netloc or parts.path.startswith("/"):
                continue
            target = file.parent / unquote(parts.path) if parts.path else file
            if not target.is_file():
                raise ValueError(f"{file.name} 缺少本地文件 {link}")
            if parts.fragment and target in pages and unquote(parts.fragment) not in pages[target].anchors:
                raise ValueError(f"{file.name} 找不到手册段落 {link}")
        for image in page.images:
            data = (file.parent / image).read_bytes()
            if not data.startswith(b"\x89PNG\r\n\x1a\n") or b"IEND" not in data[-12:]:
                raise ValueError(f"截图不是完整的 PNG 文件 {image}")
            original = seen.setdefault(sha256(data).digest(), image)
            if image != original:
                raise ValueError(f"不同步骤用了完全相同的截图，请核对工程、岗位和操作结果 {original} / {image}")
    for name in ("blueprint-shatin-form", "blueprint-shatin-preview", "blueprint-review",
                 "blueprint-bridge", "rebuild-pump-23-offline-transfer"):
        if f"images/{name}.png" not in home.images:
            raise ValueError(f"缺少关键步骤的实测图 {name}")


if __name__ == "__main__":
    check()
    print("手册配图、引用与锚点检查通过")
