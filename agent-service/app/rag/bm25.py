"""从本地规则快照构建词法索引。召回分数与最终准入分开计算。"""

import math
import re
import unicodedata
from collections import Counter
from collections.abc import Sequence
from dataclasses import dataclass
from pathlib import Path
from types import MappingProxyType

from .chunking import DEFAULT_KNOWLEDGE_DIR, RuleChunk, load_rule_chunks
from .rules_store import RuleSearchHit


_TERMS = frozenset("""
公开活动 活动 活动详情 可见场次 场次 变更 改期 场馆 通知 站内通知 已读 未读 通知对象
确认卡片 卡片 名额 有效期 终态 预占 锁定 失败 切换 确认 超时 断网 查单 恢复
账号 登录 改密 密码 登录令牌 数据隔离 智能助手
普通预约 预约 资格 条件 预约窗口 预约开始时间 预约截止时间 剩余名额 取消 取消预约
已确认预约 预约订单 热门场次 专属通道 热点模式 专属申请入口
候补 候补队列 申请候补 排队 转正 自动转正 退出候补 失效 过期 等待中 队首 规则
""".split())
_BOUNDARIES = frozenset("不 不能 不会 无法 已 未 仍 尚未 之前 之后 截止 到期 原有 重新 自动 主动".split())
_STOP = re.compile("有没有|请问|怎么|什么|可以|是否|一下|如何|[的了吗呢啊吧]")
_PART = re.compile(r"[0-9]+(?:\s*(?:分钟|小时|秒|天|次|个))|[a-z0-9]+|[\u3400-\u9fff]+")
_WORDS = _TERMS | _BOUNDARIES
_MAX_WORD = max(map(len, _WORDS))


def _normalize(text: str) -> str:
    return unicodedata.normalize("NFKC", text).casefold()


def _tokens(text: str, vocabulary: set[str] | None = None) -> list[str]:
    """查询概念按原文区间合并未知的重叠双字词，索引侧保留所有词频。"""
    tokens = []
    for match in _PART.finditer(_STOP.sub(" ", _normalize(text))):
        part = match[0]
        if part[0].isascii():
            tokens.append("".join(part.split()))
            continue
        unknown_start = None
        for i, char in enumerate(part):
            if char in _BOUNDARIES:
                tokens.append(char)
            for size in range(3, min(_MAX_WORD, len(part) - i) + 1):
                word = part[i:i + size]
                if word in _WORDS:
                    tokens.append(word)
            pair = part[i:i + 2]
            if len(pair) == 2 and vocabulary is not None and pair not in vocabulary:
                if unknown_start is None:
                    unknown_start = i
                continue
            if unknown_start is not None:
                tokens.append(part[unknown_start:i + 1])
                unknown_start = None
            if len(pair) == 2:
                tokens.append(pair)
    return tokens


def tokenize(text: str) -> list[str]:
    return _tokens(text)


def idf(n: int, df: int) -> float:
    return math.log(1.0 + (n - df + 0.5) / (df + 0.5))


def chunk_hit(chunk: RuleChunk, score: float) -> RuleSearchHit:
    return RuleSearchHit(
        citationId=chunk.point_id, title=chunk.title, source=chunk.source,
        excerpt=" ".join(chunk.text.partition("\n")[2].split())[:220],
        text=chunk.text, score=score,
    )


@dataclass(frozen=True)
class BM25Candidate:
    chunk: RuleChunk
    score: float
    rank: int
    term_coverage: float
    oov_ratio: float
    residual_coverage: float
    has_residual_terms: bool

    def admitted(self, min_score: float, min_coverage: float) -> bool:
        return (
            self.score >= min_score and self.term_coverage >= min_coverage
            and (not self.has_residual_terms or self.residual_coverage > 0)
        )


class LocalBM25Index:
    def __init__(self, chunks: Sequence[RuleChunk]) -> None:
        self.chunks_by_id = MappingProxyType({chunk.point_id: chunk for chunk in chunks})
        if not chunks or len(self.chunks_by_id) != len(chunks):
            raise ValueError("规则切片不能为空，且 ID 必须唯一")
        topics = _TERMS | {_normalize(c.title.split(" / ")[-1]) for c in chunks}
        self._topics = re.compile("|".join(map(re.escape, sorted(topics, key=len, reverse=True))))
        self._tf = {c.point_id: Counter(tokenize(c.text)) for c in chunks}
        self._body = {c.point_id: set(tokenize(c.text.partition("\n")[2])) for c in chunks}
        self.df = Counter(term for counts in self._tf.values() for term in counts)
        self._vocabulary = set(self.df)
        self._idf = {term: idf(len(chunks), df) for term, df in self.df.items()}
        self._avg_length = sum(counts.total() for counts in self._tf.values()) / len(chunks)

    @classmethod
    def from_chunks(cls, chunks: Sequence[RuleChunk]) -> "LocalBM25Index":
        return cls(chunks)

    @classmethod
    def from_knowledge_dir(cls, knowledge_dir: Path = DEFAULT_KNOWLEDGE_DIR) -> "LocalBM25Index":
        return cls.from_chunks(load_rule_chunks(knowledge_dir))

    def recall(self, query: str, limit: int) -> list[BM25Candidate]:
        terms = dict.fromkeys(tokenize(query))
        known = [term for term in terms if term in self._vocabulary]
        if not known or limit <= 0:
            return []
        concepts = set(_tokens(query, self._vocabulary))
        oov_ratio = len(concepts - self._vocabulary) / len(concepts)
        residual = set(_tokens(self._topics.sub(" ", _normalize(query)), self._vocabulary))

        k1, b = 1.5, 0.75
        scored = []
        for point_id, counts in self._tf.items():
            norm = k1 * (1 - b + b * counts.total() / self._avg_length)
            score = sum(
                self._idf[t] * counts[t] * (k1 + 1) / (counts[t] + norm)
                for t in known if t in counts
            )
            if score > 0:
                scored.append((point_id, score))
        scored.sort(key=lambda item: item[1], reverse=True)
        return [
            BM25Candidate(
                chunk=self.chunks_by_id[pid], score=score, rank=rank,
                term_coverage=len(concepts.intersection(self._tf[pid])) / len(concepts),
                oov_ratio=oov_ratio,
                residual_coverage=len(residual & self._body[pid]) / len(residual) if residual else 0.0,
                has_residual_terms=bool(residual),
            )
            for rank, (pid, score) in enumerate(scored[:limit], 1)
        ]

    def search(
        self, query: str, top_k: int = 4, min_score: float = 1.5, min_coverage: float = 0.25,
    ) -> list[RuleSearchHit]:
        return [
            chunk_hit(c.chunk, c.score) for c in self.recall(query, len(self.chunks_by_id))
            if c.admitted(min_score, min_coverage)
        ][:top_k]
