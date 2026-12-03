import re
import unicodedata
from dataclasses import dataclass
from hashlib import sha256
from pathlib import Path
from uuid import NAMESPACE_URL, uuid5

from app.config import SERVICE_DIR


RULE_POINT_NAMESPACE = NAMESPACE_URL
DEFAULT_KNOWLEDGE_DIR = SERVICE_DIR / "knowledge"
DEFAULT_MAX_CHUNK_CHARS = 500

_DOC_ID = re.compile(r"[a-z0-9][a-z0-9_-]*")
_HEADING = re.compile(r"^ {0,3}(#{1,3})(?:[ \t]+([^\n]*)|$)", re.MULTILINE)
_PARAGRAPH_BREAK = re.compile(r"\n(?:[ \t]*\n)+")
_SENTENCE_END = re.compile(r"[。！？；\n]|[.!?;](?=\s|$)")


@dataclass(frozen=True)
class RuleChunk:
    point_id: str
    doc_id: str
    section_anchor: str
    chunk_index: int
    title: str
    source: str
    text: str
    content_hash: str


def _heading_text(heading: re.Match[str]) -> str:
    return re.sub(r"(?:^|[ \t]+)#+[ \t]*$", "", heading[2] or "").strip()


def _section_anchor(heading: str) -> str:
    normalized = unicodedata.normalize("NFKC", heading).casefold()
    normalized = re.sub(r"[^\w\s-]", "", normalized)
    return re.sub(r"\s+", "-", normalized).strip("-")


def _split_paragraph(paragraph: str, limit: int) -> list[str]:
    parts = []
    while len(paragraph) > limit:
        split_at = max(
            (match.end() for match in _SENTENCE_END.finditer(paragraph, 0, limit + 1)
             if match.end() <= limit),
            default=limit,
        )
        parts.append(paragraph[:split_at].rstrip())
        paragraph = paragraph[split_at:].lstrip()
    if paragraph:
        parts.append(paragraph)
    return parts


def _split_body(body: str, limit: int) -> list[str]:
    if len(body) <= limit:
        return [body]

    parts = []
    pending = ""
    for paragraph in map(str.strip, _PARAGRAPH_BREAK.split(body)):
        if len(paragraph) > limit:
            if pending:
                parts.append(pending)
            parts.extend(_split_paragraph(paragraph, limit))
            pending = ""
        elif not pending:
            pending = paragraph
        elif len(pending) + 2 + len(paragraph) <= limit:
            pending += "\n\n" + paragraph
        else:
            parts.append(pending)
            pending = paragraph
    if pending:
        parts.append(pending)
    return parts


def _document_chunks(path: Path, limit: int) -> list[RuleChunk]:
    doc_id = path.stem
    if _DOC_ID.fullmatch(doc_id) is None:
        raise ValueError(f"规则文档文件名必须为小写 ASCII slug：{path.name}")

    markdown = path.read_text(encoding="utf-8")
    headings = list(_HEADING.finditer(markdown))
    if not headings or headings[0][1] != "#" or not _heading_text(headings[0]):
        raise ValueError(f"规则文档缺少一级标题：{path.name}")
    if len(headings) == 1:
        raise ValueError(f"规则文档缺少二级或三级小节：{path.name}")

    doc_title = _heading_text(headings[0])
    anchors: set[str] = set()
    chunks = []
    for index, heading in enumerate(headings[1:], start=1):
        if heading[1] == "#":
            raise ValueError(f"规则文档只能有一个一级标题：{path.name}")
        section_title = _heading_text(heading)
        anchor = _section_anchor(section_title)
        if not anchor or anchor in anchors:
            raise ValueError(f"规则文档的小节锚点为空或重复：{path.name} / {section_title}")
        anchors.add(anchor)

        next_heading = headings[index + 1].start() if index + 1 < len(headings) else len(markdown)
        body = markdown[heading.end():next_heading].strip()
        if not body:
            raise ValueError(f"规则小节正文不能为空：{path.name} / {section_title}")

        title = f"{doc_title} / {section_title}"
        source = f"knowledge/{path.name}#{anchor}"
        for chunk_index, part in enumerate(_split_body(body, limit)):
            text = f"{title}\n{part}"
            chunks.append(RuleChunk(
                point_id=str(uuid5(RULE_POINT_NAMESPACE, f"localhub:rule:{doc_id}:{anchor}:{chunk_index}")),
                doc_id=doc_id,
                section_anchor=anchor,
                chunk_index=chunk_index,
                title=title,
                source=source,
                text=text,
                content_hash=sha256(f"{title}\n{source}\n{text}".encode("utf-8")).hexdigest(),
            ))
    return chunks


def load_rule_chunks(
    knowledge_dir: Path = DEFAULT_KNOWLEDGE_DIR,
    *,
    max_chunk_chars: int = DEFAULT_MAX_CHUNK_CHARS,
) -> list[RuleChunk]:
    if max_chunk_chars < 1:
        raise ValueError("规则切片正文的最大字符数必须为正数")
    if not knowledge_dir.is_dir():
        raise ValueError(f"规则文档目录不存在：{knowledge_dir}")

    paths = sorted((path for path in knowledge_dir.glob("*.md") if path.is_file()), key=lambda path: path.name)
    if not paths:
        raise ValueError(f"规则文档目录中没有 Markdown 文件：{knowledge_dir}")

    chunks = [chunk for path in paths for chunk in _document_chunks(path, max_chunk_chars)]
    if not chunks:
        raise ValueError("规则文档目录未生成任何切片")
    if len({chunk.point_id for chunk in chunks}) != len(chunks):
        raise ValueError("规则切片 ID 必须唯一")
    return chunks
