import argparse
import sys
from collections import defaultdict
from contextlib import closing
from pathlib import Path

from pydantic import ValidationError
from pydantic_settings import SettingsError
from qdrant_client.http.exceptions import ResponseHandlingException, UnexpectedResponse

# 支持直接执行本脚本
sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from app.config import Settings
from app.rag import (
    DEFAULT_KNOWLEDGE_DIR,
    CollectionConfigError,
    DashScopeEmbeddingClient,
    EmbeddingError,
    RuleChunk,
    RulesVectorStore,
    create_qdrant_client,
    load_rule_chunks,
)


def _print_dry_run(chunks: list[RuleChunk]) -> None:
    documents: dict[str, list[RuleChunk]] = defaultdict(list)
    for chunk in chunks:
        documents[chunk.doc_id].append(chunk)
    print(f"Dry run: documents={len(documents)}, chunks={len(chunks)}")
    for doc_id, doc_chunks in documents.items():
        sample = doc_chunks[0]
        print(f"  {doc_id}: chunks={len(doc_chunks)}; sample {sample.title} [{sample.source}]")


def main() -> int:
    parser = argparse.ArgumentParser(description="Ingest or search LocalHub public rules.")
    parser.add_argument("--knowledge-dir", type=Path, default=DEFAULT_KNOWLEDGE_DIR)
    mode = parser.add_mutually_exclusive_group() # 禁止同时传 --dry-run 和 --query
    mode.add_argument("--dry-run", action="store_true", help="Validate the corpus and preview chunks offline.")
    mode.add_argument("--query", help="Search the configured collection without ingesting.")
    parser.add_argument("--top-k", type=int, default=4, metavar="1-20")
    args = parser.parse_args()
    if not 1 <= args.top_k <= 20:
        parser.error("--top-k must be between 1 and 20")

    if args.query is None:
        try:
            chunks = load_rule_chunks(args.knowledge_dir)
        except UnicodeError:
            print("Corpus error: rule documents must be UTF-8.", file=sys.stderr)
            return 1
        except (OSError, ValueError) as exc:
            print(f"Corpus error: {exc}", file=sys.stderr)
            return 1
        if args.dry_run:
            _print_dry_run(chunks)
            return 0

    try:
        settings = Settings()
        if args.query is None and settings.qdrant_collection == settings.qdrant_managed_collection:
            raise CollectionConfigError("拒绝导入治理集合：QDRANT_COLLECTION 与 QDRANT_MANAGED_COLLECTION 同名。")
        with DashScopeEmbeddingClient(settings) as embedder, closing(create_qdrant_client(settings)) as client:
            store = RulesVectorStore(client, settings.qdrant_collection)
            if args.query is None:
                summary = store.ingest(chunks, embedder)
                print("Ingest: " + ", ".join(f"{key}={value}" for key, value in summary.items()))
            else:
                hits = store.search(args.query, embedder, top_k=args.top_k)
                print(f"Search: hits={len(hits)}")
                for hit in hits:
                    print(f"  {hit['score']:.4f} {hit['title']} [{hit['source']}]\n    {hit['excerpt']}")
    except (ValidationError, SettingsError):
        print("Invalid agent-service configuration or vector data.", file=sys.stderr)
        return 1
    except (CollectionConfigError, EmbeddingError) as exc:
        print(str(exc), file=sys.stderr)
        return 1
    except UnexpectedResponse as exc:
        print(f"Qdrant error: HTTP {exc.status_code}", file=sys.stderr)
        return 1
    except (ResponseHandlingException, KeyError, RuntimeError, ValueError) as exc:
        print(f"Rule operation failed ({type(exc).__name__}).", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
