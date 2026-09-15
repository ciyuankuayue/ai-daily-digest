package com.bupt.aidigest.repository;

import com.bupt.aidigest.entity.DailyDigestEntity;
import java.time.LocalDate;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

/**
 * G03：日报表 Repository。
 *
 * <p>findByDigestDate 返回 Optional 而不是直接返回实体 —— 逼调用方处理"这天还没有日报"的情况，
 * 而不是拿到 null 之后 NPE。uk_digest_date 保证最多一条，语义上就是 Optional。
 */
public interface DailyDigestRepository extends JpaRepository<DailyDigestEntity, Long> {

    Optional<DailyDigestEntity> findByDigestDate(LocalDate date);

    /** 最近出过日报的日期，倒序。前端日期选择器用。 */
    List<DailyDigestEntity> findByOrderByDigestDateDesc(Pageable pageable);

    /**
     * G38：找出早于 cutoff 的日报 id。清理任务先拿 id 删子表，再删主表 ——
     * 分两步是因为 JPA 的 delete 不支持跨表 JOIN，而"先删子后删主"这个顺序本身也必须显式写出来。
     */
    @Query("select d.id from DailyDigestEntity d where d.digestDate < :cutoff")
    List<Long> findIdsBefore(@Param("cutoff") LocalDate cutoff);

    /** G38：按 id 批量删除日报成品。 */
    @Modifying
    @Query("delete from DailyDigestEntity d where d.id in :ids")
    int deleteByIds(@Param("ids") Collection<Long> ids);
}
