package com.bupt.aidigest.repository;

/**
 * 类别四：数据持久化。MySQL 存日报 + 历史，供检索 / RAG 雏形。
 * TODO M5: Spring Data JPA / MyBatis；M8 接检索。
 */
public interface DigestRepository {
    void save(String date, String markdown);
    String findByDate(String date);
}
