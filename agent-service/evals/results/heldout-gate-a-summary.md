# LocalHub 规则检索评测 · heldout

## 评测配置

```json
{
  "git_sha": "0b0b2d0b05a24e856fa890cae1fce57adfd9324f",
  "corpus_hash": "86b7f9f20447a07abccb9a27cc476e723913b07cdd94efd2dcfdbdfda287414f",
  "dataset_hash": "fdc42adb00d7b9f775b8bbcaf3d0bb3565ca9928ac67461a2556940c6a2bf26f",
  "config": {
    "mode": "hybrid_rerank",
    "tag": "direction-a-heldout-gate-a",
    "top_k": 4,
    "compare_baseline": "dense",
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

## 总体及分类指标

| 指标 | 总体 | exact_term | paraphrase | multi_clause | easy_oos | weak_bait_oos | hard_oos |
|---|---:|---:|---:|---:|---:|---:|---:|
| count | 68 | 14 | 14 | 10 | 6 | 9 | 15 |
| positives | 38 | 14 | 14 | 10 | 0 | 0 | 0 |
| negatives | 30 | 0 | 0 | 0 | 6 | 9 | 15 |
| retrieval_error_rate | 0 | 0 | 0 | 0 | 0 | 0 | 0 |
| degradation_rate | 0 | 0 | 0 | 0 | 0 | 0 | 0 |
| hit_at_1 | 0.842105 | 1 | 0.571429 | 1 | — | — | — |
| recall_at_4 | 0.934211 | 1.000000 | 0.857143 | 0.950000 | — | — | — |
| mrr_at_4 | 0.894737 | 1.000000 | 0.714286 | 1.000000 | — | — | — |
| all_required_at_4 | 0.921053 | 1 | 0.857143 | 0.900000 | — | — | — |
| returned_precision | 0.357456 | 0.273810 | 0.375000 | 0.450000 | — | — | — |
| positive_empty_rate | 0.026316 | 0 | 0.071429 | 0 | — | — | — |
| dense_recall_at_8 | 0.973684 | 1.000000 | 0.928571 | 1.000000 | — | — | — |
| bm25_recall_at_8 | 0.842105 | 1.000000 | 0.571429 | 1.000000 | — | — | — |
| rrf_recall_at_8 | 0.973684 | 1.000000 | 0.928571 | 1.000000 | — | — | — |
| union_recall | 0.973684 | 1.000000 | 0.928571 | 1.000000 | — | — | — |
| bm25_unique_hits | 0 | 0 | 0 | 0 | — | — | — |
| oos_rejection_rate | 0.566667 | — | — | — | 1 | 1 | 0.133333 |
| false_acceptance_rate | 0.433333 | — | — | — | 0 | 0 | 0.866667 |
| hard_oos_rejection_rate | 0.133333 | — | — | — | — | — | 0.133333 |
| avg_ms | 330.771085 | 395.243414 | 321.064100 | 355.102820 | 165.550800 | 315.834100 | 338.485913 |
| p50_ms | 322.449100 | 338.657100 | 312.230400 | 322.449100 | 115.152000 | 301.014000 | 326.024100 |
| p95_ms | 457.953600 | 731.416100 | 393.763800 | 505.722100 | 346.993600 | 398.852800 | 457.487000 |

## 配对统计

```json
{
  "wins": 5,
  "losses": 0,
  "ties": 33,
  "p_value": 0.0625,
  "family_count": 29,
  "seed": 42,
  "bootstrap_samples": 2000,
  "deltas": {
    "hit_at_1": 0.13157894736842105,
    "recall_at_4": 0.039473684210526314,
    "mrr_at_4": 0.07894736842105264
  },
  "ci_95": {
    "hit_at_1": [
      0.02857142857142857,
      0.25
    ],
    "recall_at_4": [
      -0.04878048780487805,
      0.12857142857142856
    ],
    "mrr_at_4": [
      0.013157894736842105,
      0.15447154471544716
    ]
  }
}
```

## 基线指标

```json
{
  "count": 68,
  "positives": 38,
  "negatives": 30,
  "retrieval_error_rate": 0,
  "degradation_rate": 0,
  "hit_at_1": 0.7105263157894737,
  "recall_at_4": 0.8947368421052632,
  "mrr_at_4": 0.8157894736842105,
  "all_required_at_4": 0.8421052631578947,
  "returned_precision": 0.28289473684210525,
  "positive_empty_rate": 0,
  "dense_recall_at_8": 0.8947368421052632,
  "oos_rejection_rate": 0.36666666666666664,
  "false_acceptance_rate": 0.6333333333333333,
  "hard_oos_rejection_rate": 0,
  "avg_ms": 155.71955735295512,
  "p50_ms": 129.56649999978254,
  "p95_ms": 259.93170000037935
}
```

## 门禁 A

```json
{
  "engineering_passed": false,
  "statistically_significant": false,
  "checks": {
    "oos_minimum": false,
    "oos_non_regression": true,
    "hard_oos_no_new_acceptance": true,
    "hit_at_1_net_wins": true,
    "recall_at_4": true,
    "all_required_at_4": true,
    "mrr_at_4": true
  },
  "net_wins": 5,
  "hard_oos_new_false_acceptances": 0
}
```
