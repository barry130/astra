package com.astral.system.controller;

import com.astral.common.annotation.RequiresPermission;
import com.astral.common.exception.BusinessException;
import com.astral.common.result.Result;
import com.astral.schema.PostgresSchemaCatalog;
import com.astral.schema.SchemaRegistry;
import com.astral.schema.SqlIdentifiers;
import io.swagger.v3.oas.annotations.Operation;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Exposes deployed catalog facts and differences without running schema DDL. */
@RestController
@RequestMapping("/api/v1/admin/system/table-schema")
@RequiredArgsConstructor
public class TableSchemaCatalogController {
    private final JdbcTemplate jdbc;
    private final PostgresSchemaCatalog catalog = new PostgresSchemaCatalog();

    @GetMapping("/{tableName}/catalog")
    @Operation(summary = "校验数据库索引与迁移约束")
    @RequiresPermission("admin:system:schema:view")
    @Transactional(readOnly = true)
    public Result<PostgresSchemaCatalog.Report> inspect(@PathVariable String tableName) {
        SqlIdentifiers.requireValid(tableName, "tableName");
        var schema = SchemaRegistry.getSchema(tableName);
        if (schema == null) throw new BusinessException("SYS009");
        return Result.success(jdbc.execute(
                (ConnectionCallback<PostgresSchemaCatalog.Report>) connection -> catalog.inspect(connection, schema)));
    }
}
