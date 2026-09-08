# AI 每日技术情报生成器 · 构建计划

> 这是你（2027 届北邮 CS 本科）Java 后端 / AI 应用方向的**主推简历项目**。
> 它从零构建，每个模块同时是：① 一个能跑的后端能力 ② 一个面试可深挖的话题 ③ 你学习系统里对应八股知识的实战落点。
> **状态：2026-09-08 已推进到 M3 —— M0 骨架、M1 三源抓取、M2 并发编排、M3 Redis 去重+缓存均实测验证通过。** 详见下方「已跑通验证」。

## 为什么是它（而不是继续堆 vibe 项目）

- 你目前唯一"能从零参与、讲得最透"的项目候选。数字人 / 客服系统 / 三层 agent 都是 vibe 或简陋 demo，一问就崩。
- 覆盖后端核心：定时任务、并发、缓存、限流、持久化、第三方 API 集成、可观测。
- 贴合你的"靠近 AI"诉求：LLM 集成、Prompt、Agent 编排、RAG 雏形。
- 对齐你整理的《Java 后端 AI 面试题》6 大类别（见下），是天然的面试叙事——把这一个项目做扎实，等于把那 6 类面试题都准备了真实案例。

## 对齐：项目模块 ↔ 你的《Java 后端 AI 面试题》6 类

| 面试题类别（来自你的飞书资料） | 本项目对应模块 | 关联你的学习主题 |
|---|---|---|
| 一、数据、接口与类型契约 | 数据模型 DTO、多源适配接口契约 | 数据结构、序列化 |
| 二、高并发、流式响应与异步处理 | 线程池并发抓取、CompletableFuture、SSE 流式输出 | 并发编程（AQS / 线程池） |
| 三、状态管理、业务流程与架构 | Pipeline 编排、调度/去重状态、配置 | 系统设计 |
| 四、性能、安全、成本与数据持久化 | Redis 去重/缓存、MySQL 存储、令牌桶限流 | Redis、MySQL 锁 / MVCC |
| 五、工程化、运维与可观测性 | 日志、Metrics、健康检查、Docker | 工程素养 |
| 六、核心 AI 特性与集成 | LLM API 集成、Prompt 管理、重试降级、RAG | AI 应用 |

## 构建顺序（每个模块 = 一次"讲解 + 可运行代码 + 面试追问"）

- **M0** 初始化：Spring Boot + Maven + 模块划分（✅ 骨架跑通：`Started AiDailyDigestApplication in ~5s`，Tomcat 8080）
- **M1** 数据模型与接口契约（类别一）：`SourceArticle` DTO、多源 `Fetcher` 适配接口（✅ 完成：`RssFetcher` 兼容 Atom + RSS 2.0，`FetcherConfig` 注册三源，**加新源 = 加一个 `@Bean`，上层零改动**）
- **M2** 定时调度 + 并发抓取（类别二）：`@Scheduled` + `ThreadPoolExecutor` + `CompletableFuture` + 超时/异常隔离（✅ 完成：`/api/digest/run` 实测两源并发，总耗时 ~870ms < 串行 ~1.6s，线程 fetcher-1/fetcher-2）
- **M3** 清洗与去重（类别四）：Redis SETNX 指纹去重 + latest 读缓存（✅ 完成：两连跑 new 43→0 / dup 0→43；latest 0.32s→0.054s，TTL 2003s=30min+随机）
- **M4-a** 限流 + 降级（类别四/系统设计）：手写令牌桶 `TokenBucketLimiter` + 降级到旧数据（✅ 完成：/run 连打 5 次 = 200/200/200/**429/429**；`--digest.simulate-down=true` 下 /latest 返回 `degraded=true` 且仍有 3 源旧数据）
- **M4-b** LLM 集成（类别六）：API 调用 + Prompt 模板（⏳ 需 API Key，未开始）
- **M5** 持久化（类别四）：MySQL 存日报 + 历史检索（RAG 雏形）
- **M6** 推送（类别二/三）：邮件 + Web（SSE 流式输出 LLM 结果）
- **M7** 可观测与部署（类别五）：日志 / Metrics / 健康检查 / Docker
- **M8** 简历叙事 + 20 分钟答辩稿：把真实数据回填简历

## 怎么用这个项目

每完成一个模块：① 我讲原理 ② 写可运行代码 ③ 你本地跑起来看输出 ④ 我出 2–3 道该模块的面试追问，你练答。模块做完，简历对应段落就能写真实数据，而不是编。

## 运行前提

- JDK 17、Maven 3.9+
- `mvn clean install` 拉依赖
- Redis（M3 起）、MySQL（M5 起）本地或 Docker
- LLM API Key（M4 起，可用免费额度）

## 怎么跑起来（本机实测）

> ⚠️ Git Bash 里的 `mvn` 是坏的（classworlds 报错），**必须用 `mvn.cmd`**。
> ⚠️ 本机全局 JAVA_HOME 是 JDK 24（Spring 官方只支持到 22）。**已装本地 JDK 21（`C:\Users\19284\jdk-21`），跑项目请用 `dev-run.cmd`**（它临时切 JAVA_HOME，不动系统全局）。

**推荐：双击或命令行执行 `dev-run.cmd`**（用 JDK 21 + mvn.cmd，一键启动）。

或手动：
```powershell
cd C:\Users\19284\WorkBuddy\2026-08-25-17-57-13\ai-daily-digest
set JAVA_HOME=C:\Users\19284\jdk-21
D:\apache-maven-3.9.10-bin\apache-maven-3.9.10\bin\mvn.cmd spring-boot:run
```

起来后浏览器 / curl 触发一次并发抓取：

```bash
curl http://localhost:8080/api/digest/run
```

**2026-09-07 实测输出**（真实数据，非 mock）：

| 源 | 格式 | 条数 | 耗时 | 样例 |
|---|---|---|---|---|
| 阮一峰的网络日志 | Atom | 3 | 206ms | 科技爱好者周刊（第 411 期）… |
| 博客园首页 | Atom | 20 | 60ms | 【小记】图片托管从又拍云迁移到腾讯云 EO + COS… |
| InfoQ 中国 | **RSS 2.0** | 20 | 16ms | AWS 开源 Kiro Crew，让 Coding Agent 异步跑起来 |

日志里的并发铁证（**三源在同一毫秒被三个线程同时启动**，总耗时 207ms）：

```
16:59:33.110 [nio-exec-6] ==> digest run start, 3 sources
16:59:33.110 [fetcher-1] [阮一峰的网络日志] fetch start on thread fetcher-1
16:59:33.110 [fetcher-3] [InfoQ 中国]       fetch start on thread fetcher-3   ← 同一毫秒
16:59:33.110 [fetcher-2] [博客园首页]        fetch start on thread fetcher-2   ← 同一毫秒
16:59:33.126 [fetcher-3] [InfoQ 中国]       fetch done: 20 articles, 16 ms
16:59:33.170 [fetcher-2] [博客园首页]        fetch done: 20 articles, 60 ms
16:59:33.316 [fetcher-1] [阮一峰的网络日志]  fetch done: 3 articles, 206 ms
16:59:33.317 [nio-exec-6] <== digest run done, 3 ok / 0 failed
```

> 注意：InfoQ 是 RSS 2.0，与 Atom 有 3 处格式差异（entry/item、link 属性 vs 文本、时间格式），
> 已在 `RssFetcher` 内部全部兼容 —— **上层代码零改动**。详见 `docs/踩坑记录.md` 坑 7。

## M3：Redis 去重 + 缓存（2026-09-08 实测）

**环境**：Docker Desktop + `redis:7` 容器（`docker run -d -p 6379:6379 --name redis7 redis:7`；容器已存在时报 name 冲突，`docker start redis7` 即可）。

**① 去重铁证**（清空指纹后连跑两次 `/api/digest/run`）：

| 源 | 第 1 次 | 第 2 次 |
|---|---|---|
| 阮一峰的网络日志 | new=3 / dup=0 | new=0 / dup=3 |
| 博客园首页 | new=20 / dup=0 | new=0 / dup=20 |
| InfoQ 中国 | new=20 / dup=0 | new=0 / dup=20 |

核心在 `DedupService`：`SETNX dedup:article:{指纹} TTL=3天` —— 抢到 = 第一次见 = 放行；没抢到 = 见过 = 拦下。单命令原子，天然幂等。

**② 缓存命中对比**（`GET /api/digest/latest`）：

- 第 1 次：MISS → 回源重建 → 写缓存，**0.32s**，`fromCache=false`
- 第 2 次：HIT，**0.054s**（快 6 倍），`fromCache=true`
- TTL = 30min + 随机 0~5min（`ttl` 实测 2003s，防雪崩打散）

`LatestCacheService` 读路径四步 = 三兄弟防御的完整实现：
先查缓存 → 未命中 `SETNX` 互斥锁重建（**防击穿**）→ 等锁重试 → 兜底自建；写缓存 TTL 加随机（**防雪崩**）；本接口 key 固定无穿透风险，若按 id 查文章需缓存空值/布隆过滤器（**防穿透**）。
