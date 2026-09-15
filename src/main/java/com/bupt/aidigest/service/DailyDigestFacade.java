package com.bupt.aidigest.service;

import com.bupt.aidigest.model.DailyDigestView;
import java.time.LocalDate;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/**
 * J7：日报生成的**降级编排层**。
 *
 * <p>为什么不把 try-catch 写进 DailyDigestService.generate 里：
 * generate 是 @Transactional 的，**方法一旦吞掉异常，事务就会正常提交**，
 * 于是"生成一半"的脏数据被提交进了库 —— 比抛异常还糟（不报错但数据是错的）。
 * 异常必须让它抛出去触发回滚；失败记录和降级必须在**事务外**做。
 * 所以这里多一层编排，职责就一句话：**保证调用永不见异常，但失败一定留痕。**
 *
 * <p>降级链路：
 * <ol>
 *   <li>正常生成 → 返回 READY；</li>
 *   <li>抛异常 → 记 FAILED（独立事务，因为主事务已回滚）→ 返回今天已有的内容；</li>
 *   <li>什么都没有 → 返回 EMPTY 视图。<b>EMPTY 不是失败</b>，源站今天没更新而已。</li>
 * </ol>
 *
 * <p>定时任务和手动接口都走这里，两个入口**共用同一套降级策略** ——
 * 否则会出现"手动触发有兜底、凌晨定时任务裸奔"这种最容易被漏掉的坑。
 */
@Slf4j
@Service
public class DailyDigestFacade {

    private final DailyDigestService service;

    public DailyDigestFacade(DailyDigestService service) {
        this.service = service;
    }

    /**
     * 安全地生成日报：任何异常都在这一层终结。
     *
     * @param date 日报日期
     * @param degradedHint true 表示这是重试/补跑，日志里标注出来方便排障
     */
    public DailyDigestView generateSafely(LocalDate date, boolean degradedHint) {
        try {
            return service.generate(date);
        } catch (Exception e) {
            // 注意顺序：先留痕（写 FAILED），再降级返回。
            // 反过来写的话，一旦留痕本身也抛异常，用户连降级内容都拿不到。
            log.error("[digest] 生成 {} 日报失败，进入降级: {}", date, e.toString());
            try {
                service.markFailed(date, e);
            } catch (Exception inner) {
                log.error("[digest] 连失败留痕都失败了（数据库可能不可用）: {}", inner.toString());
            }
            return fallback(date, degradedHint);
        }
    }

    public DailyDigestView generateSafely(LocalDate date) {
        return generateSafely(date, false);
    }

    /** 兜底：返回今天已有的内容（哪怕只有半截），都没有就 EMPTY。 */
    private DailyDigestView fallback(LocalDate date, boolean degradedHint) {
        try {
            DailyDigestView existing = service.get(date);
            if ("READY".equals(existing.status()) && existing.itemCount() > 0) {
                log.warn("[digest] 降级：返回 {} 已有的 {} 条内容（本次生成失败）",
                        date, existing.itemCount());
                return new DailyDigestView(existing.date(), "READY", existing.itemCount(),
                        existing.updatedAt(), existing.errorMsg(), true, existing.items());
            }
            return existing;
        } catch (Exception e) {
            log.error("[digest] 降级也失败，返回空日报: {}", e.toString());
            return DailyDigestView.empty(date);
        }
    }

    /** 读日报同样不允许抛异常 —— 读路径挂了比写路径挂了更容易被用户看到。 */
    public DailyDigestView getSafely(LocalDate date) {
        try {
            return service.get(date);
        } catch (Exception e) {
            log.error("[digest] 读取 {} 日报失败，返回空: {}", date, e.toString());
            return DailyDigestView.empty(date);
        }
    }

    public java.util.List<LocalDate> listDatesSafely(int limit) {
        try {
            return service.listDates(limit);
        } catch (Exception e) {
            log.error("[digest] 查询日报日期列表失败: {}", e.toString());
            return java.util.List.of();
        }
    }
}
