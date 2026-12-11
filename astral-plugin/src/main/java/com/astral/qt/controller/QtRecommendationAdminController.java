package com.astral.qt.controller;

import com.astral.common.annotation.RequiresPermission;
import com.astral.common.result.Result;
import com.astral.qt.recommend.RecommendContract;
import com.astral.qt.recommend.RecommendStore;
import com.astral.qt.recommend.RecommendationAdminService;
import com.astral.qt.recommend.RecommendationService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequiredArgsConstructor
@RequestMapping("/api/v1/admin/qt/recommend")
public class QtRecommendationAdminController {
    private final RecommendationAdminService admin;
    private final RecommendationService recommendations;
    private final RecommendStore store;

    @GetMapping("/overview")
    @RequiresPermission(value = "admin:qt:recommend:view", name = "用户曲风推荐分析")
    public Result<RecommendationAdminService.Overview> overview() {
        return Result.success(admin.overview());
    }

    @GetMapping("/users")
    @RequiresPermission(value = "admin:qt:recommend:view", name = "用户曲风推荐分析")
    public Result<RecommendationAdminService.Page<RecommendationAdminService.Listener>> users(
            @RequestParam(defaultValue = "1") int pageNum,
            @RequestParam(defaultValue = "20") int pageSize,
            @RequestParam(required = false) String search) {
        return Result.success(admin.users(pageNum, pageSize, search));
    }

    @GetMapping("/catalog")
    @RequiresPermission(value = "admin:qt:recommend:view", name = "用户曲风推荐分析")
    public Result<RecommendationAdminService.Page<RecommendationService.SongView>> catalog(
            @RequestParam(defaultValue = "1") int pageNum,
            @RequestParam(defaultValue = "20") int pageSize,
            @RequestParam(required = false) String platform,
            @RequestParam(required = false) String label) {
        return Result.success(admin.catalog(pageNum, pageSize, platform, label));
    }

    @GetMapping("/users/{uid}/analysis")
    @RequiresPermission(value = "admin:qt:recommend:view", name = "用户曲风推荐分析")
    public Result<RecommendationService.UserAnalysis> analysis(
            @PathVariable long uid,
            @RequestParam(defaultValue = "1") int pageNum,
            @RequestParam(defaultValue = "20") int pageSize) {
        return Result.success(recommendations.userAnalysis(uid, pageNum, pageSize));
    }

    @PostMapping("/users/{uid}/preview")
    @RequiresPermission(value = "admin:qt:recommend:view", name = "用户曲风推荐分析")
    public Result<RecommendationService.Recommendation> preview(
            @PathVariable long uid,
            @RequestParam(required = false) String nonce,
            @RequestBody RecommendContract.Selection input) {
        return Result.success(recommendations.preview(uid, input, nonce));
    }

    @PutMapping("/catalog/{songId}")
    @RequiresPermission(value = "admin:qt:recommend:edit", name = "推荐规则维护")
    public Result<RecommendationService.SongView> updateSong(
            @PathVariable long songId, @RequestBody RecommendContract.CatalogEdit input) {
        return Result.success(admin.updateSong(songId, input));
    }

    @DeleteMapping("/catalog/{songId}")
    @RequiresPermission(value = "admin:qt:recommend:edit", name = "推荐规则维护")
    public Result<Boolean> deleteSong(@PathVariable long songId) {
        return Result.success(admin.deleteSong(songId));
    }

    @PutMapping("/users/{uid}/history/{songId}")
    @RequiresPermission(value = "admin:qt:recommend:edit", name = "推荐规则维护")
    public Result<RecommendationService.History> updateHistory(
            @PathVariable long uid, @PathVariable long songId, @RequestBody RecommendContract.HistoryEdit input) {
        return Result.success(admin.updateHistory(uid, songId, input));
    }

    @DeleteMapping("/users/{uid}/history/{songId}")
    @RequiresPermission(value = "admin:qt:recommend:edit", name = "推荐规则维护")
    public Result<Boolean> deleteHistory(@PathVariable long uid, @PathVariable long songId) {
        return Result.success(admin.deleteHistory(uid, songId));
    }

    @GetMapping("/rules")
    @RequiresPermission(value = "admin:qt:recommend:view", name = "用户曲风推荐分析")
    public Result<RecommendContract.RuleState> rules() {
        return Result.success(store.rules());
    }

    @PutMapping("/rules")
    @RequiresPermission(value = "admin:qt:recommend:edit", name = "推荐规则维护")
    public Result<RecommendContract.RuleState> save(@RequestBody RecommendContract.RuleState input) {
        return Result.success(store.saveRules(input));
    }

    @PostMapping("/reanalyze")
    @RequiresPermission(value = "admin:qt:recommend:edit", name = "推荐规则维护")
    public Result<Integer> reanalyze(@RequestParam(defaultValue = "100") int limit) {
        return Result.success(store.reanalyze(limit));
    }
}
