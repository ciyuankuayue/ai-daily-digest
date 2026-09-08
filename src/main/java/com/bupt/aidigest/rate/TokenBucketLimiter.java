package com.bupt.aidigest.rate;

/**
 * M4-a：令牌桶限流器（手写单机版，30 行讲清限流原理）。
 *
 * <p>比喻：景区闸机 + 发令牌的窗口。
 *   - 桶 = 窗口旁一个最多装 capacity 个令牌的盒子（装满就不再发，令牌不囤积）；
 *   - 补令牌 = 窗口按固定速度 refillPerSec 往盒子里放新令牌；
 *   - 放行 = 每个请求进来必须先从盒子里拿走 1 个令牌，拿不到就被拦在闸机外。
 *
 * <p>两个关键性质（面试点）：
 *   ① 桶有容量上限 → 允许一定程度的突发流量（攒了 3 个令牌，可以同时放行 3 个请求），
 *      这是令牌桶和"漏桶/固定窗口计数"最大的区别：漏桶是绝对匀速，令牌桶允许突发。
 *   ② 补令牌是"按时间差补"而不是"定时器每秒补一次" → 无后台线程、零定时器开销。
 *
 * <p>单机版局限（面试追问必答）：这个实现只在**单个 JVM 进程内**有效，
 * 多实例部署时每台机器各限各的（总量 = N × 阈值）。要全局限流得把计数器放到 Redis，
 * 用 Lua 脚本保证"读-判断-写"原子性 —— 记关键词即可，不深挖。
 */
public class TokenBucketLimiter {

    private final double capacity;      // 桶容量：最多囤几个令牌 = 允许的突发量
    private final double refillPerSec;  // 补令牌速度：每秒往桶里放几个

    private double tokens;              // 当前桶里的令牌数
    private long lastRefillNano;        // 上次补令牌的时间戳（纳秒，比毫秒精度高）

    public TokenBucketLimiter(double capacity, double refillPerSec) {
        this.capacity = capacity;
        this.refillPerSec = refillPerSec;
        this.tokens = capacity;                 // 初始满桶：服务刚启动时允许一批突发
        this.lastRefillNano = System.nanoTime();
    }

    /**
     * 尝试拿 1 个令牌。
     *
     * @return true = 放行；false = 被限流（调用方应直接返回 429，不要再去打源站）
     *
     * <p>为什么 synchronized 而不是 Atomic？
     * "补令牌 + 判断 + 扣减"是三步复合操作，必须整体原子 —— 这正是 M3 里讲过的
     * 「GET + SET 有间隙、SETNX 一条命令原子」的同族问题。这里用 synchronized
     * 把三步锁成一步（单机内最省事的做法）。
     */
    public synchronized boolean tryAcquire() {
        refill();
        if (tokens >= 1.0) {
            tokens -= 1.0;
            return true;
        }
        return false;
    }

    /** 按"距上次补充过了多少秒"补令牌，桶满了就溢出丢弃（不能无限囤）。 */
    private void refill() {
        long now = System.nanoTime();
        double elapsedSec = (now - lastRefillNano) / 1_000_000_000.0;
        if (elapsedSec > 0) {
            tokens = Math.min(capacity, tokens + elapsedSec * refillPerSec);
            lastRefillNano = now;
        }
    }

    /** 调试用：看当前桶里还有几个令牌。 */
    public synchronized double availableTokens() {
        refill();
        return tokens;
    }
}
