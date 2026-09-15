package com.bupt.aidigest.util;

import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;

/**
 * G15：全项目唯一的时间口径。
 *
 * <p>为什么要有这个类：原来代码里散着 12 处 {@code LocalDateTime.now()} /
 * {@code ZoneId.systemDefault()}，它们全部依赖 **JVM 启动时的默认时区**。
 * 这意味着同一份代码：在你本机（Asia/Shanghai）跑出来是"今天"，
 * 丢到一台 UTC 的云服务器上就变成了"昨天" —— 而日报是按日期分区的
 * （{@code daily_digest.digest_date} 有唯一索引），时区一变，
 * 同一天会生成两期日报，或者当天的日报直接查不到。
 * 更麻烦的是这种 bug **不报错**，只是内容看起来不对。
 *
 * <p>为什么写死 Asia/Shanghai 而不是读系统时区：
 * 这个产品的语义就是"我的北京时间早报"。业务时区是**需求的一部分**，
 * 不该由部署环境决定。要支持多时区用户，正确做法是把它变成用户配置，
 * 而不是偷偷依赖 JVM 默认值。
 *
 * <p>顺带解决可测试性：所有时间都从这一个 Clock 出去，
 * 将来要测"跨天""跨年"的边界，只需要换掉这里的实现，不用改业务代码。
 */
public final class AppClock {

    /** 业务时区。整个项目只有这一处声明它。 */
    public static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    /** Spring Bean 形态，供需要注入 Clock 的地方使用。 */
    public static final Clock CLOCK = Clock.system(ZONE);

    private AppClock() {
    }

    /** 当前时刻。业务代码一律用这个，不要写 {@code LocalDateTime.now()}。 */
    public static LocalDateTime now() {
        return LocalDateTime.now(CLOCK);
    }

    /** 当前日期（业务时区下）。日报的分区键就是它。 */
    public static LocalDate today() {
        return LocalDate.now(CLOCK);
    }
}
