from pathlib import Path
from typing import Literal

from pydantic import Field, HttpUrl, SecretStr, field_validator
from pydantic_settings import BaseSettings, SettingsConfigDict


SERVICE_DIR = Path(__file__).resolve().parents[1]
RetrievalMode = Literal["dense", "bm25", "hybrid", "hybrid_rerank"]


class Settings(BaseSettings):
    model_config = SettingsConfigDict(
        env_file=SERVICE_DIR / ".env",
        env_file_encoding="utf-8",
        env_ignore_empty=True,
        extra="ignore",
        hide_input_in_errors=True,
    )

    localhub_base_url: HttpUrl = HttpUrl("http://127.0.0.1:8080")
    qdrant_url: HttpUrl = HttpUrl("http://127.0.0.1:6333")
    qdrant_collection: str = "localhub_rules"
    rule_source_mode: Literal["files", "managed"] = "files"
    qdrant_managed_collection: str = "localhub_rules_managed"
    localhub_internal_token: SecretStr | None = Field(default=None, repr=False, exclude=True)
    rule_sync_timeout_seconds: float = Field(default=90.0, gt=0, allow_inf_nan=False)
    agent_sqlite_path: Path = Path("data/agent_service.sqlite3")
    dashscope_base_url: HttpUrl | None = None
    dashscope_api_key: SecretStr | None = Field(default=None, repr=False, exclude=True)
    llm_model: str = "qwen-plus"
    embedding_model: str = "text-embedding-v4"
    dashscope_rerank_url: HttpUrl = HttpUrl("https://dashscope.aliyuncs.com/compatible-api/v1/reranks")
    rerank_model: str = "qwen3-rerank"
    rule_retrieval_mode: RetrievalMode = "hybrid_rerank"
    rule_min_score: float = Field(default=0.45, ge=0.0, le=1.0, allow_inf_nan=False)
    rule_top_k: int = Field(default=4, ge=1, le=6)
    rule_recall_limit: int = Field(default=8, ge=1, le=20)
    rule_rerank_candidate_limit: int = Field(default=8, ge=1, le=20)
    rule_rrf_k: int = Field(default=10, ge=1, le=200)
    rule_bm25_min_score: float = Field(default=1.5, ge=0.0, allow_inf_nan=False)
    rule_bm25_min_coverage: float = Field(default=0.20, ge=0.0, le=1.0, allow_inf_nan=False)
    rule_rerank_min_score: float | None = Field(default=0.40, ge=0.0, le=1.0, allow_inf_nan=False)
    rule_retrieval_timeout_seconds: float = Field(default=6.0, gt=0, allow_inf_nan=False)
    rule_embedding_timeout_seconds: float = Field(default=2.5, gt=0, allow_inf_nan=False)
    rule_qdrant_timeout_seconds: float = Field(default=1.0, gt=0, allow_inf_nan=False)
    rule_rerank_timeout_seconds: float = Field(default=2.5, gt=0, allow_inf_nan=False)
    rule_turn_budget_seconds: float = Field(default=10.0, gt=0, allow_inf_nan=False)
    allowed_origins: list[str] = Field(
        default_factory=lambda: [
            "http://127.0.0.1:8000",
            "http://127.0.0.1:5173",
            "http://localhost:5173",
        ]
    )
    request_timeout_seconds: float = Field(default=15.0, gt=0, allow_inf_nan=False)
    llm_timeout_seconds: float = Field(default=30.0, gt=0, allow_inf_nan=False)
    llm_max_retries: int = Field(default=3, ge=0, le=5)
    llm_retry_base_delay_seconds: float = Field(default=0.5, ge=0.0, le=10.0, allow_inf_nan=False) # 退避基础等待时间
    llm_retry_total_budget_seconds: float = Field(default=45.0, gt=0, allow_inf_nan=False) # 重试总耗时上限

    @field_validator("localhub_base_url", "qdrant_url", "dashscope_base_url", "dashscope_rerank_url")
    @classmethod
    def validate_base_url(cls, url: HttpUrl | None) -> HttpUrl | None:
        if url is not None and (
            url.username is not None
            or url.password is not None
            or url.query is not None
            or url.fragment is not None
        ):
            raise ValueError("服务地址必须去掉凭据、查询参数和片段")
        return url

    @field_validator("agent_sqlite_path")
    @classmethod
    def resolve_sqlite_path(cls, path: Path) -> Path:
        # 相对路径始终以 agent-service 为基准，启动目录变化时仍指向同一个文件。
        return SERVICE_DIR / path

    def safe_summary(self) -> dict[str, str | bool]:
        # 健康接口只输出明确列出的字段，新增配置不会自动出现在响应里。
        return {
            "localhub_base_url": str(self.localhub_base_url).rstrip("/"),
            "qdrant_url": str(self.qdrant_url).rstrip("/"),
            "qdrant_collection": self.qdrant_collection,
            "llm_model": self.llm_model,
            "embedding_model": self.embedding_model,
            "dashscope_api_key_configured": bool(self.dashscope_api_key),
        }
