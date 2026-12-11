package com.astral.qt.controller;

import com.astral.common.annotation.RateLimit;
import com.astral.common.annotation.RequiresPermission;
import com.astral.common.exception.BusinessException;
import com.astral.common.result.Result;
import com.astral.qt.recommend.ListeningIngestionService;
import com.astral.qt.recommend.RecommendContract;
import com.astral.qt.recommend.RecommendationService;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.util.List;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequiredArgsConstructor
@RequestMapping("/api/v1/app/recommend")
public class QtRecommendationController {
    private final ListeningIngestionService ingestion;
    private final RecommendationService recommendations;

    @PostMapping(value = "/listens/batch", consumes = "application/json")
    @RateLimit(key = "user", limit = 20, duration = 60)
    @RequiresPermission(value = "user:qt:recommend:write", name = "推荐偏好上报")
    public Result<RecommendContract.BatchAck> batch(HttpServletRequest request) throws IOException {
        return Result.success(ingestion.ingest(uid(request), readBatch(request)));
    }

    @PostMapping(value = "/listens/anonymous-batch", consumes = "application/json")
    @RateLimit(key = "ip", limit = 20, duration = 60)
    public Result<RecommendContract.BatchAck> anonymousBatch(HttpServletRequest request) throws IOException {
        return Result.success(ingestion.ingestAnonymous(readBatch(request)));
    }

    private static RecommendContract.Batch readBatch(HttpServletRequest request) throws IOException {
        byte[] body = request.getInputStream().readNBytes(524289);
        RecommendContract.require(body.length <= 524288, "batch exceeds 512 KiB");
        RecommendContract.Batch input;
        try {
            input = RecommendContract.JSON.readValue(body, RecommendContract.Batch.class);
        } catch (tools.jackson.core.JacksonException ex) {
            throw RecommendContract.invalid("invalid JSON batch");
        }
        return input;
    }

    @GetMapping("/daily")
    @RateLimit(key = "user", limit = 30, duration = 60)
    @RequiresPermission(value = "user:qt:recommend:read", name = "每日推荐与FM")
    public Result<RecommendationService.Recommendation> daily(
            @RequestParam(required = false) List<String> platforms,
            @RequestParam(defaultValue = "30") int limit,
            @RequestParam(required = false) String taste,
            HttpServletRequest request) {
        return Result.success(recommendations.daily(uid(request), platforms, limit, taste));
    }

    @PostMapping(value = "/features/status", consumes = "application/json")
    @RateLimit(key = "user", limit = 20, duration = 60)
    @RequiresPermission(value = "user:qt:recommend:write", name = "推荐偏好上报")
    public Result<List<RecommendContract.FeatureStatus>> featureStatus(HttpServletRequest request) throws IOException {
        byte[] body = request.getInputStream().readNBytes(65537);
        RecommendContract.require(body.length <= 65536, "status request exceeds 64 KiB");
        RecommendContract.FeatureStatusRequest input;
        try {
            input = RecommendContract.JSON.readValue(body, RecommendContract.FeatureStatusRequest.class);
        } catch (tools.jackson.core.JacksonException ex) {
            throw RecommendContract.invalid("invalid feature status request");
        }
        return Result.success(ingestion.featureStatus(uid(request), input));
    }

    @PostMapping("/fm")
    @RateLimit(key = "user", limit = 20, duration = 60)
    @RequiresPermission(value = "user:qt:recommend:read", name = "每日推荐与FM")
    public Result<RecommendationService.Recommendation> fm(
            @RequestBody RecommendContract.Selection input, HttpServletRequest request) {
        return Result.success(recommendations.fm(uid(request), input));
    }

    @PutMapping("/preference")
    @RateLimit(key = "user", limit = 30, duration = 60)
    @RequiresPermission(value = "user:qt:recommend:write", name = "推荐偏好上报")
    public Result<Void> preference(@RequestBody RecommendContract.Preference input, HttpServletRequest request) {
        recommendations.preference(uid(request), input);
        return Result.success();
    }

    private static long uid(HttpServletRequest request) {
        Object value = request.getAttribute("userId");
        if (value == null) throw BusinessException.of(401, "请先登录");
        return Long.parseLong(value.toString());
    }
}
