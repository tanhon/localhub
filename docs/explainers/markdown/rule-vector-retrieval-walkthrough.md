# AG-04 第一课：向量检索 LocalHub 规则

用“报名成功后，最迟什么时候还能撤掉订单？”搜索三段业务说明，程序会输出最接近的原文和出处。“撤掉订单”和“取消已确认的预约”用词不同，实跑时后者仍排第一。这种按语义从资料中找内容的方式叫**语义检索**。

## 先跑一次

在 Windows PowerShell 执行。练习沿用 `agent-learning` 已有的 `langchain-openai`、`langchain-core` 和 `pydantic`，无需另外安装依赖。

```powershell
Set-Location 'D:\Springboot\localhub\agent-learning'
uv run --locked --env-file ../agent-service/.env python .\_29_rule_retrieval.py
```

| 执行阶段 | 这次运行中的数据 |
| --- | --- |
| 准备规则 | 三个 `Document` 对象，每个对象有正文、标题和来源 |
| 调用向量模型 | 三段正文得到三条向量，用户问题得到一条向量。每条有 1024 个浮点数 |
| 打分 | Python 把问题向量与三条规则向量分别计算余弦相似度 |
| 输出 | 按分数从高到低取前两条，打印原文和来源 |

`_16_model_context.py` 里活动资料由我们手写进模型请求。这一步先学会让程序根据问题挑资料。**RAG** 是检索增强生成，完整流程还会把挑出的资料交给聊天模型，让它结合资料组织回答。

## 1. Document 把一段规则和它的来源放在一起

```python src=agent-learning/_29_rule_retrieval.py lines=11-22
```

- `Document` 是 LangChain 的类。调用 `Document(...)` 创建一个对象。可以先把它理解成 Java 中一个带正文和来源字段的数据对象。它在这里保存已经写好的内容，无需打开 Markdown 文件。
- `page_content` 是正文。括号内相邻的字符串字面量会拼成一个字符串。这里把规则按书写宽度折成三行，得到的正文仍是一段。
- `metadata` 是字典。跑出结果后，`rule.metadata["title"]` 会按键取出标题，`rule.metadata["source"]` 会取出来源。源文件的路径和章节由我们填写。
- `RULES` 是一个列表，三个元素各是一条规则。选择只把 `page_content` 发给向量模型，保留标题和来源用于输出。每次运行都从这三条规则开始。

三段正文摘自项目中的用户取消预约接口、主动取消候补和候补状态章节。

## 2. OpenAIEmbeddings 把文本转成可比较的数字

```python src=agent-learning/_29_rule_retrieval.py lines=54-65
```

第 55 行创建 `OpenAIEmbeddings` 实例。它是 LangChain 的向量化客户端，通过百炼的 OpenAI 兼容接口调用 `text-embedding-v4`。类名来自它使用的接口协议，本次实际请求发给 `base_url` 指定的百炼地址。构造实例时配置调用模型所需的参数，下面两个 `await` 才等待向量结果。 [百炼 Embedding 兼容接口](https://help.aliyun.com/zh/model-studio/embedding-interfaces-compatible-with-openai)

| 代码 | 这次的作用 |
| --- | --- |
| `os.environ["DASHSCOPE_BASE_URL"]` | 从当前 Python 进程的环境变量取地址。终端命令中的 `--env-file` 为运行的进程加载配置 |
| `SecretStr(os.environ["DASHSCOPE_API_KEY"])` | Pydantic 提供的类。它包装密钥，在默认字符串显示中遮住内容，客户端仍能用密钥认证 |
| `check_embedding_ctx_length=False` | LangChain 直接把原字符串交给兼容接口，由服务端处理输入。此次是三段短规则和一句问题 |
| `request_timeout=30.0`、`max_retries=0` | 为模型请求配置 30 秒的超时和 0 次 SDK 自动重试。本次程序需拿到两批结果才开始打分 |

`[rule.page_content for rule in RULES]` 是**列表推导式**。可把它读成“依次取出三个 `rule` 的正文，收集成一个列表”。它与下面这段在本练习中等效。

```python
texts = []
for rule in RULES:
    texts.append(rule.page_content)
```

- `await embedding.aembed_documents(texts)` 接收多段文本，返回一个向量列表，类型是 `list[list[float]]`。外层列表每项对应一段正文，内层列表保存一条向量的数值。
- `await embedding.aembed_query(question)` 接收一条文本，返回单条向量，类型是 `list[float]`。这次 `len(query_vector)` 是 1024，`len(rule_vectors)` 是 3。前一个长度数向量坐标，后一个长度数规则。
- `await` 会等这一次调用拿到结果再执行本函数的下一行。本脚本先拿到规则向量，再取问题向量。请求失败时，当前赋值和后续排序都无法完成。

## 3. cosine_similarity 怎么算分数

```python src=agent-learning/_29_rule_retrieval.py lines=48-51
```

余弦相似度衡量两个向量的方向接近程度。比如把向量缩成两维，`[1.0, 0.0]` 和 `[2.0, 0.0]` 方向一致，分数是 1。把第二个向量换成 `[0.0, 1.0]`，两者垂直，分数是 0。

1. `zip(left, right, strict=True)` 依次配对相同下标的数值。以 `[1.0, 0.0]` 和 `[2.0, 0.0]` 为例，配对结果是 `(1.0, 2.0)` 和 `(0.0, 0.0)`。在这里把配对结果交给 `sum(...)` 遍历，如果两个向量长度不同，`strict=True` 会让遍历抛出 `ValueError`。
2. `sum(a * b for a, b in ...)` 逐对相乘，再把乘积加起来。例子里结果是 `1.0 × 2.0 + 0.0 × 0.0 = 2.0`，这个值叫**点积**。
3. `math.hypot(*left)` 计算一个向量的长度，也就是各坐标平方相加再开方。调用时的 `*` 会把列表展开成位置参数，`math.hypot(*[3.0, 4.0])` 等效于 `math.hypot(3.0, 4.0)`，得到 5.0。
4. 用点积除以两个向量的长度之积。上例为 `2.0 / (1.0 × 2.0) = 1.0`。第 51 行是条件表达式，长度乘积为 0 时返回 0.0 来避免除零。

真实 Embedding 同样用这四步，只是每次要配对 1024 个坐标。实跑中的 `0.7325` 是方向相似度，不能读成“这条规则有 73.25% 的概率适用”。

## 4. 排序后取前 K 条

```python src=agent-learning/_29_rule_retrieval.py lines=67-78
```

- 此处的 `zip(RULES, rule_vectors, strict=True)` 把第一条规则和第一条向量配在一起，第二条和第二条配在一起。计算余弦相似度时也用到了 `zip`，那里配对的是坐标。
- 每次循环算出一个 `(分数, Document)` 元组。元组可以理解为固定位置的一组值。列表 `ranked` 因此能同时保留分数和规则，排序之后也能找到原文。
- `lambda hit: hit[0]` 是一个小函数。排序时，Python 把一项 `hit` 交给它，它返回元组第 0 项，也就是分数。`ranked.sort(..., reverse=True)` 直接把原列表按分数从大到小排列。
- `ranked[:top_k]` 是切片，从列表开头取出前 `top_k` 项。`for score, rule in ...` 把二元组的两项分别赋给 `score` 和 `rule`。最后 `f"{score:.4f}"` 以四位小数显示分数，排序比较使用原始分数。

## 5. 终端里的参数怎样传到 main

```python src=agent-learning/_29_rule_retrieval.py lines=81-86
```

`if __name__ == "__main__"` 判断这个文件是否作为脚本直接运行。直接运行时会解析终端参数。从其他文件导入 `cosine_similarity` 时可以单独调用函数。

- `argparse.ArgumentParser()` 创建 Python 标准库的参数解析器。`nargs="?"` 表示可以提供一个位置参数，也可以省略。省略时使用 `DEFAULT_QUESTION`。
- `--top-k` 是可选参数。`type=int` 把终端文本转换成整数，`choices=range(1, len(RULES) + 1)` 把允许值限制在 1、2、3。填 0 时参数解析器直接给出用法错误。
- `parser.parse_args()` 读完参数后返回一个对象。`--top-k` 对应的属性叫 `args.top_k`。最后 `asyncio.run(...)` 启动并运行 `main(args.question, args.top_k)`。

## 6. 实跑结果和你可以改的一处

| 实际输入 | 观察结果 |
| --- | --- |
| 默认问题，Top-K 为 2 | 首条是“取消已确认的预约” `0.7325`，第二条是“退出还在等待的候补” `0.6480` |
| “活动停车是否收费？”，Top-K 为 1 | 三段资料都没讲停车，程序仍返回最相近的一条“取消已确认的预约” `0.4181` |

练习时把默认 Top-K 从 2 改为 1，先预测控制台里的“规则数”和输出条数，再运行验证。试着指出决定向量化条数和决定打印条数的两行分别在哪里。

## 7. 对照 Hello-Agents 第八章

先看 §8.3.2 的资料处理和查询流程，再看 §8.3.3 的两个调用。`rag_tool.execute("add_text", ...)` 把一段文字加入知识库。本练习的 `RULES` 承担资料来源的角色。`rag_tool.execute("search", query=..., limit=3, min_score=0.1)` 发起检索，其中 `limit` 对应本练习的 Top-K，`min_score` 额外限制结果要达到的最低分。停车问题说明为什么在把结果交给回答模型之前，还需要判断资料是否足以回答。 [Hello-Agents §8.3](https://github.com/datawhalechina/hello-agents/blob/main/docs/chapter8/%E7%AC%AC%E5%85%AB%E7%AB%A0%20%E8%AE%B0%E5%BF%86%E4%B8%8E%E6%A3%80%E7%B4%A2.md#832-rag系统工作原理)
