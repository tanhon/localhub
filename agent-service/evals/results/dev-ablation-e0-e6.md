# 开发集消融对比

| 指标 | e0 | e1 | e2 | e3 | e4 | e5 | e6 |
|---|---:|---:|---:|---:|---:|---:|---:|
| count | 44 | 44 | 44 | 44 | 44 | 44 | 44 |
| positives | 28 | 28 | 28 | 28 | 28 | 28 | 28 |
| negatives | 16 | 16 | 16 | 16 | 16 | 16 | 16 |
| retrieval_error_rate | 0 | 0 | 0 | 0 | 0 | 0 | 0 |
| degradation_rate | 0 | 0 | 0 | 0 | 0 | 0 | 0 |
| hit_at_1 | 0.464286 | 0.642857 | 0.464286 | 0.607143 | 0.678571 | 0.678571 | 0.714286 |
| recall_at_4 | 0.732143 | 0.660714 | 0.732143 | 0.892857 | 0.928571 | 0.928571 | 0.964286 |
| mrr_at_4 | 0.601190 | 0.678571 | 0.601190 | 0.741071 | 0.800595 | 0.800595 | 0.833333 |
| all_required_at_4 | 0.642857 | 0.607143 | 0.642857 | 0.857143 | 0.892857 | 0.892857 | 0.928571 |
| returned_precision | 0.214286 | 0.273810 | 0.214286 | 0.267857 | 0.446429 | 0.422619 | 0.437500 |
| positive_empty_rate | 0 | 0.107143 | 0 | 0 | 0 | 0 | 0 |
| dense_recall_at_8 | 0.732143 | — | 0.946429 | 0.946429 | 0.946429 | 0.946429 | — |
| oos_rejection_rate | 0.375000 | 0.500000 | 0 | 0.250000 | 0.500000 | 0.500000 | 0.500000 |
| false_acceptance_rate | 0.625000 | 0.500000 | 1 | 0.750000 | 0.500000 | 0.500000 | 0.500000 |
| hard_oos_rejection_rate | 0 | 0.375000 | 0 | 0 | 0 | 0 | 0 |
| avg_ms | 129.327557 | 0.192900 | 7.920911 | 8.187380 | 189.079036 | 196.309091 | 214.924798 |
| p50_ms | 113.463800 | 0.188600 | 6.365400 | 6.954800 | 198.117300 | 203.513800 | 211.275500 |
| p95_ms | 207.614700 | 0.288400 | 17.730800 | 16.542200 | 258.485500 | 249.653200 | 263.277200 |
| bm25_recall_at_8 | — | 0.946429 | — | 0.946429 | — | 0.946429 | — |
| rrf_recall_at_8 | — | — | — | 0.946429 | — | 0.946429 | — |
| union_recall | — | — | — | 0.982143 | — | 0.982143 | — |
| bm25_unique_hits | — | — | — | 1 | — | 1 | — |

## 与 E0 的配对统计

```json
{
  "e1": {
    "wins": 7,
    "losses": 2,
    "ties": 19,
    "p_value": 0.1796875,
    "deltas": {
      "hit_at_1": 0.17857142857142858,
      "recall_at_4": -0.07142857142857142,
      "mrr_at_4": 0.07738095238095238
    },
    "ci_95": {
      "hit_at_1": [
        0.0,
        0.37037037037037035
      ],
      "recall_at_4": [
        -0.22,
        0.06896551724137931
      ],
      "mrr_at_4": [
        -0.08045977011494251,
        0.2243589743589744
      ]
    },
    "family_count": 20,
    "seed": 42,
    "bootstrap_samples": 2000
  },
  "e2": {
    "wins": 0,
    "losses": 0,
    "ties": 28,
    "p_value": 1.0,
    "deltas": {
      "hit_at_1": 0,
      "recall_at_4": 0.0,
      "mrr_at_4": 0.0
    },
    "ci_95": {
      "hit_at_1": [
        0.0,
        0.0
      ],
      "recall_at_4": [
        0.0,
        0.0
      ],
      "mrr_at_4": [
        0.0,
        0.0
      ]
    },
    "family_count": 20,
    "seed": 42,
    "bootstrap_samples": 2000
  },
  "e3": {
    "wins": 4,
    "losses": 0,
    "ties": 24,
    "p_value": 0.125,
    "deltas": {
      "hit_at_1": 0.14285714285714285,
      "recall_at_4": 0.16071428571428573,
      "mrr_at_4": 0.13988095238095238
    },
    "ci_95": {
      "hit_at_1": [
        0.03225806451612903,
        0.2916666666666667
      ],
      "recall_at_4": [
        0.05357142857142857,
        0.2857142857142857
      ],
      "mrr_at_4": [
        0.0673076923076923,
        0.21666666666666667
      ]
    },
    "family_count": 20,
    "seed": 42,
    "bootstrap_samples": 2000
  },
  "e4": {
    "wins": 7,
    "losses": 1,
    "ties": 20,
    "p_value": 0.0703125,
    "deltas": {
      "hit_at_1": 0.21428571428571427,
      "recall_at_4": 0.19642857142857142,
      "mrr_at_4": 0.19940476190476192
    },
    "ci_95": {
      "hit_at_1": [
        0.03333333333333333,
        0.4230769230769231
      ],
      "recall_at_4": [
        0.07692307692307693,
        0.3225806451612903
      ],
      "mrr_at_4": [
        0.07758620689655173,
        0.34946236559139787
      ]
    },
    "family_count": 20,
    "seed": 42,
    "bootstrap_samples": 2000
  },
  "e5": {
    "wins": 7,
    "losses": 1,
    "ties": 20,
    "p_value": 0.0703125,
    "deltas": {
      "hit_at_1": 0.21428571428571427,
      "recall_at_4": 0.19642857142857142,
      "mrr_at_4": 0.19940476190476192
    },
    "ci_95": {
      "hit_at_1": [
        0.0,
        0.4444444444444444
      ],
      "recall_at_4": [
        0.08064516129032258,
        0.3269230769230769
      ],
      "mrr_at_4": [
        0.05448717948717949,
        0.3649425287356322
      ]
    },
    "family_count": 20,
    "seed": 42,
    "bootstrap_samples": 2000
  },
  "e6": {
    "wins": 8,
    "losses": 1,
    "ties": 19,
    "p_value": 0.0390625,
    "deltas": {
      "hit_at_1": 0.25,
      "recall_at_4": 0.23214285714285715,
      "mrr_at_4": 0.23214285714285715
    },
    "ci_95": {
      "hit_at_1": [
        0.03571428571428571,
        0.48148148148148145
      ],
      "recall_at_4": [
        0.11538461538461539,
        0.3548387096774194
      ],
      "mrr_at_4": [
        0.08680555555555557,
        0.3914141414141414
      ]
    },
    "family_count": 20,
    "seed": 42,
    "bootstrap_samples": 2000
  }
}
```

## 评测配置

```json
{
  "git_sha": "0b0b2d0b05a24e856fa890cae1fce57adfd9324f",
  "corpus_hash": "86b7f9f20447a07abccb9a27cc476e723913b07cdd94efd2dcfdbdfda287414f",
  "dataset_hash": "297a8145fa24b3daf44d89d2aa3d86c76ee3c03b50c71f6b695cc60d5839c54a",
  "config": {
    "mode": "ablation",
    "tag": "direction-a-dev-ablation-frozen",
    "top_k": 4,
    "compare_baseline": null,
    "min_score": 0.45,
    "embedding_model": "text-embedding-v4",
    "collection": "localhub_rules",
    "consistency_checked": true,
    "dense_unthresholded": false,
    "overrides": {},
    "shared_embedding": true,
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
    "rerank_timeout_seconds": 2.5,
    "experiments": {
      "e0": {
        "mode": "dense"
      },
      "e1": {
        "mode": "bm25"
      },
      "e2": {
        "mode": "dense",
        "dense_unthresholded": true,
        "recall_limit": 8
      },
      "e3": {
        "mode": "hybrid"
      },
      "e4": {
        "mode": "hybrid_rerank",
        "dense_rerank_only": true
      },
      "e5": {
        "mode": "hybrid_rerank",
        "dense_unthresholded": false
      },
      "e6": {
        "mode": "hybrid_rerank",
        "rerank_all": true
      }
    }
  }
}
```
