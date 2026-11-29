package com.astral.job.web;

import com.astral.common.annotation.RequiresPermission;
import com.astral.common.result.Result;
import com.astral.job.api.JobArtifactStorage;
import com.astral.job.artifact.JobArtifactService;
import jakarta.validation.constraints.Min;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Temporary private artifact capability. Metadata/detail APIs continue to return only artifact identities. */
@RestController
@Validated
@RequestMapping("/api/v1/admin/job/executions")
public class JobArtifactController {
    private final JobArtifactService artifacts;

    public JobArtifactController(JobArtifactService artifacts) {
        this.artifacts = artifacts;
    }

    @GetMapping("/{executionId}/artifacts/{artifactId}")
    @RequiresPermission("admin:job:execution:view")
    public Result<JobArtifactStorage.PrivateRead> read(
            @PathVariable @Min(1) long executionId, @PathVariable @Min(1) long artifactId) {
        return Result.success(artifacts.read(executionId, artifactId));
    }
}
