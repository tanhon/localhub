# 开发集交错延迟

## 两轮合计

| 指标 | dense | bm25 | hybrid | hybrid_rerank |
|---|---:|---:|---:|---:|
| count | 88 | 88 | 88 | 88 |
| p50_ms | 117.261400 | 0.289000 | 116.831000 | 312.380400 |
| p95_ms | 284.950400 | 0.555800 | 279.522200 | 502.505000 |
| avg_ms | 145.265447 | 0.338747 | 144.426030 | 335.382911 |
| normal | 88 | 88 | 88 | 88 |
| degraded | 0 | 0 | 0 | 0 |
| errors | 0 | 0 | 0 | 0 |
| timeouts | 0 | 0 | 0 | 0 |
| rerank_total_tokens | 0 | 0 | 0 | 89258 |

## 第 1 轮

| 指标 | dense | bm25 | hybrid | hybrid_rerank |
|---|---:|---:|---:|---:|
| count | 44 | 44 | 44 | 44 |
| p50_ms | 107.109900 | 0.298800 | 109.048400 | 299.110100 |
| p95_ms | 193.455400 | 0.515300 | 295.157500 | 472.990100 |
| avg_ms | 116.611266 | 0.349880 | 137.540650 | 314.427370 |
| normal | 44 | 44 | 44 | 44 |
| degraded | 0 | 0 | 0 | 0 |
| errors | 0 | 0 | 0 | 0 |
| timeouts | 0 | 0 | 0 | 0 |
| rerank_total_tokens | 0 | 0 | 0 | 44629 |

## 第 2 轮

| 指标 | hybrid_rerank | hybrid | bm25 | dense |
|---|---:|---:|---:|---:|
| count | 44 | 44 | 44 | 44 |
| p50_ms | 361.378200 | 127.958000 | 0.279200 | 156.785000 |
| p95_ms | 502.505000 | 259.808900 | 0.555800 | 317.056500 |
| avg_ms | 356.338452 | 151.311409 | 0.327614 | 173.919627 |
| normal | 44 | 44 | 44 | 44 |
| degraded | 0 | 0 | 0 | 0 |
| errors | 0 | 0 | 0 | 0 |
| timeouts | 0 | 0 | 0 | 0 |
| rerank_total_tokens | 44629 | 0 | 0 | 0 |

两轮重排共消耗 89258 个 Token，含预热合计 90283 个。

## 预热

```json
{
  "count": 4,
  "p50_ms": 307.64340000132506,
  "p95_ms": 652.6581999987684,
  "avg_ms": 328.77445000031,
  "normal": 4,
  "degraded": 0,
  "errors": 0,
  "timeouts": 0,
  "rerank_total_tokens": 1025
}
```

## 评测配置

```json
{
  "git_sha": "0b0b2d0b05a24e856fa890cae1fce57adfd9324f",
  "corpus_hash": "86b7f9f20447a07abccb9a27cc476e723913b07cdd94efd2dcfdbdfda287414f",
  "dataset_hash": "297a8145fa24b3daf44d89d2aa3d86c76ee3c03b50c71f6b695cc60d5839c54a",
  "config": {
    "mode": "latency",
    "tag": "direction-a-dev-latency-frozen",
    "top_k": 4,
    "compare_baseline": null,
    "min_score": 0.45,
    "embedding_model": "text-embedding-v4",
    "collection": "localhub_rules",
    "consistency_checked": true,
    "dense_unthresholded": false,
    "overrides": {},
    "shared_embedding": false,
    "concurrency": 1,
    "rerank_model": "qwen3-rerank",
    "rrf_k": 10,
    "bm25_min_score": 1.5,
    "bm25_min_coverage": 0.2,
    "rerank_min_score": 0.4,
    "recall_limit": 8,
    "rerank_candidate_limit": 8,
    "retrieval_timeout_seconds": 6.0,
    "embedding_timeout_seconds": 2.5,
    "qdrant_timeout_seconds": 1.0,
    "rerank_timeout_seconds": 2.5
  }
}
```
