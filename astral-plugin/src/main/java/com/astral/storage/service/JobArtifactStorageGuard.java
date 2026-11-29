package com.astral.storage.service;

import com.astral.common.exception.BusinessException;
import java.util.List;
import org.aspectj.lang.JoinPoint;
import org.aspectj.lang.annotation.Aspect;
import org.aspectj.lang.annotation.Before;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** Private execution evidence has a dedicated lifecycle; generic storage cannot publish, move, read or delete it. */
@Aspect
@Component
public class JobArtifactStorageGuard {
    private final JdbcTemplate jdbc;

    public JobArtifactStorageGuard(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    @Before(
            "execution(public * com.astral.storage.service.StorageFileService.issueDownloadUrl(..)) || execution(public * com.astral.storage.service.StorageFileService.issuePermanentUrl(..)) || execution(public * com.astral.storage.service.StorageFileService.changeVisibility(..)) || execution(public * com.astral.storage.service.StorageFileService.requestDelete(..)) || execution(public * com.astral.storage.service.FileManagerService.update(..))")
    public void requireDedicatedFileLifecycle(JoinPoint call) {
        Object[] args = call.getArgs();
        if (args.length == 0 || !(args[0] instanceof String publicId)) return;
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM sys_storage_file WHERE public_id=? AND uploader_type=?",
                Integer.class,
                publicId,
                JobArtifactStorageBridge.UPLOADER_TYPE);
        if (count != null && count > 0) throw new BusinessException("ARTIFACT_OWNER_ACTION_REQUIRED");
    }

    @Before(
            "execution(public * com.astral.storage.service.StorageFolderService.update(..)) || execution(public * com.astral.storage.service.StorageFolderService.delete(..))")
    public void requirePrivateDirectoryOwnership(JoinPoint call) {
        Object[] args = call.getArgs();
        if (args.length == 0 || !(args[0] instanceof Long id)) return;
        List<String> paths =
                jdbc.queryForList("SELECT folder_path FROM sys_storage_folder WHERE id=?", String.class, id);
        if (paths.isEmpty()) return;
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM sys_storage_folder WHERE owner_type='PLUGIN' AND owner_id='job' AND (id=? OR folder_path LIKE ? ESCAPE '!')",
                Integer.class,
                id,
                escape(paths.getFirst()) + "/%");
        if (count != null && count > 0) throw new BusinessException("ARTIFACT_OWNER_ACTION_REQUIRED");
    }

    private static String escape(String path) {
        return path.replace("!", "!!").replace("%", "!%").replace("_", "!_");
    }
}
