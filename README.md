# AI 每日技术情报生成器（AI Daily Digest）

> 定时并发抓取多个技术信息源（RSS / Atom），经清洗去重后调用大模型生成每日技术情报摘要，通过 SSE 流式输出。
> **技术栈**：Java 17 + Spring Boot 3.3 + MySQL + Redis + OkHttp + SSE。
> 下面的每张表都是**本机实测的真实数据**，不是 mock。

## 这个项目做了什么

- 抽象出统一的 `Fetcher` 多源适配接口与数据契约，新增数据源 = 加一个 `@Bean`，上层零改动。
- 覆盖后端核心链路：定时调度、并发抓取、缓存与去重、限流降级、持久化、第三方 API 集成、可观测。
- LLM 集成带**预算闸门与超时降级**：模型挂了日报照样出，只是没机器摘要。


## 怎么用这个项目

每个模块的设计取舍（为什么这么定、调过几次）都写在对应类的注释里，配合下面的实测数据一起看。

## 运行前提

- JDK 17、Maven 3.9+
- `mvn clean install` 拉依赖
- Redis、MySQL本地或 Docker
- LLM API Key

## 怎么跑起来（本机实测）

> ⚠️  `mvn.cmd`。
> ⚠️ 本地 JDK 21。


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
> 已在 `RssFetcher` 内部全部兼容 —— **上层代码零改动**。

## Redis 去重 + 缓存（2026-09-08 实测）

**环境**：Docker Desktop + `redis:7` 容器（`docker run -d -p 6379:6379 --name redis7 redis:7`；容器已存在时报 name 冲突，`docker start redis7` 即可）。

**① 去重**（清空指纹后连跑两次 `/api/digest/run`）：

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
