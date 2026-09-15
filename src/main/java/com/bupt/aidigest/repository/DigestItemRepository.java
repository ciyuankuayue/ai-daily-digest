package com.bupt.aidigest.repository;

import com.bupt.aidigest.entity.DigestItemEntity;
import java.util.Collection;
import java.util.List;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

/**
 * G03：日报条目关联表 Repository。
 */
public interface DigestItemRepository extends JpaRepository<DigestItemEntity, Long> {

    /**
     * 取一期日报的全部条目，按 rank_no 升序 —— 顺序是**生成时就定好的**，
     * 读的时候不做二次排序。
     *
     * <p>为什么顺序要落库而不是读的时候再排：排序依据（发布时间）可能缺失、可能被修正，
     * 一旦读的时候重排，同一份日报两次打开顺序就不一样了 —— 日报是**成品**，
     * 成品必须是确定的。这也呼应「便宜排序截断」那一步：排序在前、截断在后，
     * 排序结果要固化下来。
     */
    @Query("select di from DigestItemEntity di where di.digestId = :digestId order by di.rankNo")
    List<DigestItemEntity> findByDigestIdOrderByRank(@Param("digestId") Long digestId);

    /** 某篇文章是否已经进过任意一期日报（排查"这条为什么没进日报"用）。 */
    @Query("select count(di) > 0 from DigestItemEntity di where di.articleId = :articleId")
    boolean existsByArticleId(@Param("articleId") Long articleId);

    /**
     * 清空一期日报的条目。
     *
     * <p>用武之地：上一次生成抛异常留下半截数据（写了 daily_digest 但只插了一半 item），
     * 重试时如果不先清掉，rank_no 就会重复、整体顺序也会乱。
     * 清完再插 = 让「重生成」这件事变成幂等的。
     */
    @Modifying
    @Query("delete from DigestItemEntity di where di.digestId = :digestId")
    int deleteByDigestId(@Param("digestId") Long digestId);

    /** G38：按日报 id 批量删除条目。清理任务里必须先于日报主表执行。 */
    @Modifying
    @Query("delete from DigestItemEntity di where di.digestId in :ids")
    int deleteByDigestIds(@Param("ids") Collection<Long> ids);
}
