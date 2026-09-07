package com.bupt.aidigest.web;

import com.bupt.aidigest.model.FetchResult;
import com.bupt.aidigest.service.DigestService;
import java.util.List;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * M2：手动触发入口 —— 调试/演示用。
 * 生产上真正干活的是 DigestScheduler 的 @Scheduled；这个接口让"想跑就跑"，不用等定时。
 * 面试演示时：调一次这个接口，日志里能看到并发抓取全过程，比讲 PPT 有说服力。
 */
@RestController
@RequestMapping("/api/digest")
public class DigestController {

    private final DigestService digestService;

    public DigestController(DigestService digestService) {
        this.digestService = digestService;
    }

    @GetMapping("/run")
    public List<FetchResult> run() {
        return digestService.fetchAllConcurrently();
    }
}
