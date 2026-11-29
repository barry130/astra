package com.astral.schema;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.TreeSet;
import java.util.stream.Collectors;

/**
 * Schema代码生成器
 * <p>
 * 根据 {@link TableSchema} 定义，自动生成以下类型的Java代码和SQL：
 * <ul>
 *   <li>Entity实体类：包含MyBatis-Plus注解的Java实体</li>
 *   <li>Mapper接口：继承BaseMapper的MyBatis-Plus Mapper</li>
 *   <li>Service接口：继承IService的Service层接口</li>
 *   <li>ServiceImpl实现类：继承ServiceImpl的Service实现</li>
 *   <li>Controller控制器：包含分页查询、CRUD等标准REST接口</li>
 *   <li>建表SQL：CREATE TABLE语句（支持MySQL / PostgreSQL方言）</li>
 *   <li>变更SQL：ALTER TABLE语句（支持MySQL / PostgreSQL方言，对比新旧Schema差异）</li>
 * </ul>
 * </p>
 * <p>
 * 所有生成方法均为静态方法，无状态，线程安全。
 * </p>
 */
public class SchemaCodeGenerator {

    /**
     * 生成Entity实体类代码
     * <p>
     * 根据Schema定义生成包含MyBatis-Plus注解的Java实体类，包括：
     * <ul>
     *   <li>@TableName 表名映射</li>
     *   <li>@TableId 主键策略</li>
     *   <li>@TableLogic 逻辑删除标记</li>
     *   <li>@Version 乐观锁标记</li>
     *   <li>@TableField 列名映射和自动填充策略</li>
     *   <li>@JsonProperty JSON序列化控制</li>
     *   <li>非数据库字段（exist = false）</li>
     * </ul>
     * </p>
     *
     * @param schema 表Schema定义
     * @return 生成的Entity类源代码
     */
    public static String generateEntity(TableSchema schema) {
        StringBuilder sb = new StringBuilder();
        String packageName = schema.getPackageName();
        String className = schema.getClassName();

        boolean hasTableId = schema.getFields().stream().anyMatch(f -> Boolean.TRUE.equals(f.getIsPrimaryKey()));
        boolean hasTableLogic = schema.getFields().stream().anyMatch(f -> Boolean.TRUE.equals(f.getIsLogicDelete()));
        boolean hasVersion = schema.getFields().stream().anyMatch(f -> Boolean.TRUE.equals(f.getIsVersion()));
        boolean hasTableField = schema.getFields().stream().anyMatch(SchemaCodeGenerator::needsTableField)
                || (schema.getNonDbFields() != null && !schema.getNonDbFields().isEmpty());
        boolean hasJsonIgnore = schema.getFields().stream().anyMatch(f -> Boolean.TRUE.equals(f.getIsJsonIgnore()));
        boolean hasList = schema.getFields().stream().anyMatch(f -> isListType(f.getFieldType()))
                || (schema.getNonDbFields() != null
                        && schema.getNonDbFields().stream().anyMatch(f -> isListType(f.getFieldType())));

        // 统一用 TreeSet 输出字典序 import，保证生成结果与 Spotless/Palantir 的 import 排序一致。
        TreeSet<String> imports = new TreeSet<>();
        imports.add("com.baomidou.mybatisplus.annotation.TableName");
        if (schema.getClockPolicy() == TableSchema.ClockPolicy.UTC_DATABASE) {
            imports.add("com.astral.common.annotation.DatabaseUtc");
        }
        if (hasTableId) {
            imports.add("com.baomidou.mybatisplus.annotation.IdType");
            imports.add("com.baomidou.mybatisplus.annotation.TableId");
        }
        if (hasTableLogic) {
            imports.add("com.baomidou.mybatisplus.annotation.TableLogic");
        }
        if (hasVersion) {
            imports.add("com.baomidou.mybatisplus.annotation.Version");
        }
        if (hasTableField) {
            imports.add("com.baomidou.mybatisplus.annotation.FieldFill");
            imports.add("com.baomidou.mybatisplus.annotation.TableField");
        }
        if (hasJsonIgnore) {
            imports.add("com.fasterxml.jackson.annotation.JsonProperty");
        }
        // 字段声明了 jsonFormat 时按该格式收发日期（如 "yyyy-MM-dd HH:mm:ss"）：用于兼容已发布客户端
        // 发送的非 ISO 时间字符串，否则 Jackson 无法反序列化到 LocalDateTime（详见 CODING_GUIDE §3.6）。
        boolean hasJsonFormat = schema.getFields().stream()
                .anyMatch(f -> f.getJsonFormat() != null && !f.getJsonFormat().isBlank());
        if (hasJsonFormat) {
            imports.add("com.fasterxml.jackson.annotation.JsonFormat");
        }
        // 实体 String 字段若对应库表 VARCHAR(N)，生成 @Size(max=N)：入参超长时由 Bean Validation
        // 拦截为 400（COMMON002），避免打到 DB 触发 value too long 的未捕获 500（详见 CODING_GUIDE §3.6）。
        // max 严格等于 schema 里声明的 length（即 DDL 宽度），绝不改小，否则会误杀合法长值。
        boolean hasSize =
                schema.getFields().stream().anyMatch(f -> isVarchar(f) && f.getLength() != null && f.getLength() > 0);
        if (hasSize) {
            imports.add("jakarta.validation.constraints.Size");
        }
        // 库表 NOT NULL 且无默认值、非自动填充的列，生成 @NotNull：入参缺失时由 Bean Validation
        // 拦截为 400，避免打到 DB 触发 not-null 约束的未捕获 500（详见 CODING_GUIDE §3.6）。
        // 有默认值/自动填充的列不标 @NotNull，否则会误杀「靠默认值/填充补全」的合法请求。
        boolean hasNotNull = schema.getFields().stream()
                .anyMatch(f -> Boolean.TRUE.equals(f.getIsRequired())
                        && !Boolean.TRUE.equals(f.getIsPrimaryKey())
                        && f.getDefaultValue() == null
                        && f.getIsAutoFill() == null);
        if (hasNotNull) {
            imports.add("jakarta.validation.constraints.NotNull");
        }
        boolean hasLocalDate = schema.getFields().stream().anyMatch(f -> "LocalDate".equals(f.getFieldType()));
        boolean hasLocalDateTime = schema.getFields().stream().anyMatch(f -> "LocalDateTime".equals(f.getFieldType()));
        if (hasLocalDate) {
            imports.add("java.time.LocalDate");
        }
        if (hasLocalDateTime) {
            imports.add("java.time.LocalDateTime");
        }
        if (schema.getFields().stream().anyMatch(field -> "BigDecimal".equals(field.getFieldType()))
                || (schema.getNonDbFields() != null
                        && schema.getNonDbFields().stream()
                                .anyMatch(field -> "BigDecimal".equals(field.getFieldType())))) {
            imports.add("java.math.BigDecimal");
        }
        if (hasList) {
            imports.add("java.util.List");
        }
        imports.add("lombok.Data");

        sb.append("package ").append(packageName).append(";\n\n");
        imports.forEach(i -> sb.append("import ").append(i).append(";\n"));
        sb.append("\n");
        sb.append("@Data\n");
        if (schema.getClockPolicy() == TableSchema.ClockPolicy.UTC_DATABASE) {
            sb.append("@DatabaseUtc\n");
        }
        sb.append("@TableName(\"").append(schema.getTableName()).append("\")\n");
        sb.append("public class ").append(className).append(" {\n\n");

        for (FieldSchema field : schema.getFields()) {
            if (Boolean.TRUE.equals(field.getIsPrimaryKey())) {
                sb.append("    @TableId(type = IdType.")
                        .append(field.getMybatisPlusIdType() != null ? field.getMybatisPlusIdType() : "INPUT")
                        .append(")\n");
            }
            if (Boolean.TRUE.equals(field.getIsLogicDelete())) {
                sb.append("    @TableLogic\n");
            }
            if (Boolean.TRUE.equals(field.getIsVersion())) {
                sb.append("    @Version\n");
            }
            if (Boolean.TRUE.equals(field.getIsJsonIgnore())) {
                sb.append("    @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)\n");
            }
            if (field.getJsonFormat() != null && !field.getJsonFormat().isBlank()) {
                sb.append("    @JsonFormat(pattern = \"")
                        .append(field.getJsonFormat())
                        .append("\")\n");
            }
            boolean hasColumnName = !field.getColumnName().equals(field.getFieldName());
            // 自动填充策略：优先使用 schema 中声明的，否则按字段名约定
            String autoFill = field.getIsAutoFill();
            if (autoFill == null) {
                String fn = field.getFieldName();
                if ("createTime".equals(fn) || "createdAt".equals(fn)) {
                    autoFill = "INSERT";
                } else if ("updateTime".equals(fn) || "updatedAt".equals(fn)) {
                    autoFill = "INSERT_UPDATE";
                }
            }
            boolean hasAutoFill = autoFill != null;
            if (hasColumnName || hasAutoFill) {
                sb.append("    @TableField(");
                if (hasColumnName && hasAutoFill) {
                    sb.append("value = \"")
                            .append(field.getColumnName())
                            .append("\", fill = FieldFill.")
                            .append(autoFill)
                            .append(")");
                } else if (hasColumnName) {
                    sb.append("\"").append(field.getColumnName()).append("\")");
                } else {
                    sb.append("fill = FieldFill.").append(autoFill).append(")");
                }
                sb.append("\n");
            }
            if (isVarchar(field) && field.getLength() != null && field.getLength() > 0) {
                sb.append("    @Size(max = ").append(field.getLength()).append(")\n");
            }
            if (Boolean.TRUE.equals(field.getIsRequired())
                    && !Boolean.TRUE.equals(field.getIsPrimaryKey())
                    && field.getDefaultValue() == null
                    && field.getIsAutoFill() == null) {
                sb.append("    @NotNull\n");
            }
            sb.append("    private ")
                    .append(field.getFieldType())
                    .append(" ")
                    .append(field.getFieldName())
                    .append(";\n\n");
        }

        if (schema.getNonDbFields() != null) {
            for (FieldSchema field : schema.getNonDbFields()) {
                sb.append("    @TableField(exist = false)\n");
                sb.append("    private ")
                        .append(field.getFieldType())
                        .append(" ")
                        .append(field.getFieldName())
                        .append(";\n\n");
            }
        }

        if (sb.length() > 1 && sb.charAt(sb.length() - 2) == '\n') {
            sb.setLength(sb.length() - 1);
        }
        sb.append("}\n");
        return sb.toString();
    }

    /**
     * 生成Mapper接口代码
     * <p>
     * 生成继承 {@code BaseMapper<Entity>} 的MyBatis-Plus Mapper接口，
     * 自带基础CRUD方法，无需手动编写SQL。
     * </p>
     *
     * @param schema 表Schema定义
     * @return 生成的Mapper接口源代码
     */
    public static String generateMapper(TableSchema schema) {
        StringBuilder sb = new StringBuilder();
        String mapperPackage = schema.getMapperPackageName();
        String entityPackage = schema.getPackageName();
        String className = schema.getClassName();

        sb.append("package ").append(mapperPackage).append(";\n\n");
        sb.append("import ").append(entityPackage).append(".").append(className).append(";\n");
        sb.append("import com.baomidou.mybatisplus.core.mapper.BaseMapper;\n");
        sb.append("import org.apache.ibatis.annotations.Mapper;\n\n");
        sb.append("@Mapper\n");
        sb.append("public interface ")
                .append(className)
                .append("Mapper extends BaseMapper<")
                .append(className)
                .append("> {\n");
        sb.append("}\n");
        return sb.toString();
    }

    /**
     * 生成Service接口代码
     * <p>
     * 生成继承 {@code IService<Entity>} 的Service层接口，
     * 自带通用Service方法。
     * </p>
     *
     * @param schema 表Schema定义
     * @return 生成的Service接口源代码
     */
    public static String generateService(TableSchema schema) {
        StringBuilder sb = new StringBuilder();
        String servicePackage = schema.getServicePackageName();
        String entityPackage = schema.getPackageName();
        String className = schema.getClassName();

        sb.append("package ").append(servicePackage).append(";\n\n");
        sb.append("import ").append(entityPackage).append(".").append(className).append(";\n");
        sb.append("import com.baomidou.mybatisplus.spring.service.IService;\n\n");
        sb.append("public interface ")
                .append(className)
                .append("Service extends IService<")
                .append(className)
                .append("> {\n");
        sb.append("}\n");
        return sb.toString();
    }

    /**
     * 生成ServiceImpl实现类代码
     * <p>
     * 生成继承 {@code ServiceImpl<Mapper, Entity>} 的Service实现类，
     * 自动注入Mapper并实现Service接口。
     * </p>
     *
     * @param schema 表Schema定义
     * @return 生成的ServiceImpl源代码
     */
    public static String generateServiceImpl(TableSchema schema) {
        StringBuilder sb = new StringBuilder();
        String servicePackage = schema.getServicePackageName();
        String entityPackage = schema.getPackageName();
        String mapperPackage = schema.getMapperPackageName();
        String className = schema.getClassName();

        sb.append("package ").append(servicePackage).append(".impl;\n\n");
        sb.append("import ").append(entityPackage).append(".").append(className).append(";\n");
        sb.append("import ").append(mapperPackage).append(".").append(className).append("Mapper;\n");
        sb.append("import ")
                .append(servicePackage)
                .append(".")
                .append(className)
                .append("Service;\n");
        sb.append("import com.baomidou.mybatisplus.spring.service.impl.ServiceImpl;\n");
        sb.append("import org.springframework.stereotype.Service;\n\n");
        sb.append("@Service\n");
        sb.append("public class ")
                .append(className)
                .append("ServiceImpl extends ServiceImpl<")
                .append(className)
                .append("Mapper, ")
                .append(className)
                .append("> implements ")
                .append(className)
                .append("Service {\n");
        sb.append("}\n");
        return sb.toString();
    }

    /**
     * 生成Controller控制器代码
     * <p>
     * 生成包含标准RESTful CRUD接口的Controller类，包括：
     * <ul>
     *   <li>GET /page - 分页查询</li>
     *   <li>GET /{id} - 根据ID查询</li>
     *   <li>POST - 创建</li>
     *   <li>PUT /{id} - 更新</li>
     *   <li>DELETE /{id} - 删除</li>
     * </ul>
     * 路径格式：/api/v1/{module}/{tableName去除前缀}
     * </p>
     *
     * @param schema 表Schema定义
     * @return 生成的Controller源代码
     */
    public static String generateController(TableSchema schema) {
        StringBuilder sb = new StringBuilder();
        String controllerPackage = schema.getControllerPackageName();
        String servicePackage = schema.getServicePackageName();
        String entityPackage = schema.getPackageName();
        String className = schema.getClassName();
        String tableName = schema.getTableName();
        String basePath = "/api/v1/" + schema.getModuleName() + "/"
                + tableName.replace("sys_", "").replace("sequence_", "");

        sb.append("package ").append(controllerPackage).append(";\n\n");
        sb.append("import ").append(entityPackage).append(".").append(className).append(";\n");
        sb.append("import ")
                .append(servicePackage)
                .append(".")
                .append(className)
                .append("Service;\n");
        sb.append("import com.astral.common.result.Result;\n");
        sb.append("import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;\n");
        sb.append("import com.baomidou.mybatisplus.extension.plugins.pagination.Page;\n");
        sb.append("import io.swagger.v3.oas.annotations.Operation;\n");
        sb.append("import io.swagger.v3.oas.annotations.tags.Tag;\n");
        sb.append("import lombok.RequiredArgsConstructor;\n");
        sb.append("import org.springframework.web.bind.annotation.DeleteMapping;\n");
        sb.append("import org.springframework.web.bind.annotation.GetMapping;\n");
        sb.append("import org.springframework.web.bind.annotation.PathVariable;\n");
        sb.append("import org.springframework.web.bind.annotation.PostMapping;\n");
        sb.append("import org.springframework.web.bind.annotation.PutMapping;\n");
        sb.append("import org.springframework.web.bind.annotation.RequestBody;\n");
        sb.append("import org.springframework.web.bind.annotation.RequestMapping;\n");
        sb.append("import org.springframework.web.bind.annotation.RequestParam;\n");
        sb.append("import org.springframework.web.bind.annotation.RestController;\n");
        sb.append("import jakarta.validation.Valid;\n\n");
        sb.append("@Tag(name = \"").append(schema.getTableComment()).append("\")\n");
        sb.append("@RestController\n");
        sb.append("@RequestMapping(\"").append(basePath).append("\")\n");
        sb.append("@RequiredArgsConstructor\n");
        sb.append("public class ").append(className).append("Controller {\n\n");
        sb.append("    private final ")
                .append(className)
                .append("Service ")
                .append(lowercaseFirst(className))
                .append("Service;\n\n");

        sb.append("    @Operation(summary = \"分页查询\")\n");
        sb.append("    @GetMapping(\"/page\")\n");
        sb.append("    public Result<Page<")
                .append(className)
                .append(">> page(@RequestParam(defaultValue = \"1\") Integer pageNum,\n");
        sb.append(
                "                                               @RequestParam(defaultValue = \"10\") Integer pageSize)"
                        + " {\n");
        sb.append("        Page<").append(className).append("> page = new Page<>(pageNum, pageSize);\n");
        sb.append("        return Result.success(")
                .append(lowercaseFirst(className))
                .append("Service.page(page));\n");
        sb.append("    }\n\n");

        sb.append("    @Operation(summary = \"根据ID查询\")\n");
        sb.append("    @GetMapping(\"/{id}\")\n");
        sb.append("    public Result<").append(className).append("> getById(@PathVariable Long id) {\n");
        sb.append("        return Result.success(")
                .append(lowercaseFirst(className))
                .append("Service.getById(id));\n");
        sb.append("    }\n\n");

        sb.append("    @Operation(summary = \"创建\")\n");
        sb.append("    @PostMapping\n");
        sb.append("    public Result<Void> create(@Valid @RequestBody ")
                .append(className)
                .append(" entity) {\n");
        sb.append("        ").append(lowercaseFirst(className)).append("Service.save(entity);\n");
        sb.append("        return Result.success();\n");
        sb.append("    }\n\n");

        sb.append("    @Operation(summary = \"更新\")\n");
        sb.append("    @PutMapping(\"/{id}\")\n");
        sb.append("    public Result<Void> update(@PathVariable Long id, @Valid @RequestBody ")
                .append(className)
                .append(" entity) {\n");
        sb.append("        entity.setId(id);\n");
        sb.append("        ").append(lowercaseFirst(className)).append("Service.updateById(entity);\n");
        sb.append("        return Result.success();\n");
        sb.append("    }\n\n");

        sb.append("    @Operation(summary = \"删除\")\n");
        sb.append("    @DeleteMapping(\"/{id}\")\n");
        sb.append("    public Result<Void> delete(@PathVariable Long id) {\n");
        sb.append("        ").append(lowercaseFirst(className)).append("Service.removeById(id);\n");
        sb.append("        return Result.success();\n");
        sb.append("    }\n");

        sb.append("}\n");
        return sb.toString();
    }

    /**
     * 生成建表SQL
     * <p>
     * 根据Schema定义生成 CREATE TABLE IF NOT EXISTS 语句，包括：
     * <ul>
     *   <li>自动添加 id BIGINT AUTO_INCREMENT PRIMARY KEY 作为主键</li>
     *   <li>根据字段类型映射为对应的SQL类型</li>
     *   <li>NOT NULL约束（必填字段）</li>
     *   <li>AUTO_INCREMENT（自增主键）</li>
     *   <li>DEFAULT默认值</li>
     *   <li>索引创建语句（普通索引和唯一索引）</li>
     *   <li>表注释与字段注释（MySQL内联 COMMENT，PostgreSQL输出 COMMENT ON）</li>
     * </ul>
     * </p>
     * <p>
     * 支持 MySQL / PostgreSQL 两种方言（见 {@link SqlDialect}），默认按运行时数据库 PostgreSQL 生成。
     * </p>
     * <p>
     * 注：仅当Schema中未声明主键字段时，才自动补充主键列。
     * </p>
     *
     * @param schema 表Schema定义
     * @return 生成的建表SQL（PostgreSQL方言）
     */
    public static String generateCreateSql(TableSchema schema) {
        return generateCreateSql(schema, SqlDialect.POSTGRESQL);
    }

    /**
     * 生成建表SQL（指定方言）
     * <p>
     * 方言差异：
     * <ul>
     *   <li>MySQL：AUTO_INCREMENT 自增、内联 COMMENT、表选项 ENGINE/CHARSET</li>
     *   <li>PostgreSQL：BIGSERIAL 自增、COMMENT ON 注释语句</li>
     * </ul>
     * </p>
     *
     * @param schema  表Schema定义
     * @param dialect SQL方言，为空时按PostgreSQL处理
     * @return 生成的建表SQL
     */
    public static String generateCreateSql(TableSchema schema, SqlDialect dialect) {
        SqlDialect db = dialect == null ? SqlDialect.POSTGRESQL : dialect;
        SchemaPredicateValidator.validateSchema(schema);
        validateDialect(schema, db);
        StringBuilder sb = new StringBuilder();
        String tableName = schema.getTableName();
        // 标识符校验 + 加引号：表名会被拼进 DDL，未校验即构成 DDL 注入；
        // 加引号同时避免与 SQL 关键字（如 user、order）冲突
        SqlIdentifiers.requireValid(tableName, "表名");
        String quotedTable = quoteIdentifier(tableName, db);
        appendManagedConstraintNotice(sb, schema);
        sb.append("CREATE TABLE IF NOT EXISTS ").append(quotedTable).append(" (\n");

        List<String> columnDefs =
                schema.getFields().stream().map(f -> buildColumnDef(f, db)).collect(Collectors.toList());

        // Schema未声明主键字段时，才补充默认自增主键列（避免与JSON中已声明的id列重复）
        boolean hasPrimaryKey = schema.getFields().stream().anyMatch(f -> Boolean.TRUE.equals(f.getIsPrimaryKey()));
        if (!hasPrimaryKey) {
            columnDefs.add(0, buildDefaultIdColumnDef(db));
        }
        sb.append(String.join(",\n", columnDefs));

        if (db == SqlDialect.MYSQL) {
            sb.append("\n) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4");
            if (hasText(schema.getTableComment())) {
                sb.append(" COMMENT='")
                        .append(escapeSqlLiteral(schema.getTableComment()))
                        .append("'");
            }
            sb.append(";\n");
        } else {
            sb.append("\n);\n");
        }

        if (schema.getIndexes() != null) {
            for (IndexSchema index : schema.getIndexes()) {
                appendCreateIndex(sb, schema, index, quotedTable, db);
            }
        }

        // PostgreSQL：表注释与字段注释使用 COMMENT ON 语句（MySQL已内联在建表语句中）
        if (db == SqlDialect.POSTGRESQL) {
            sb.append(generateTableCommentSql(schema, !hasPrimaryKey));
        }

        return sb.toString();
    }

    /**
     * 追加一条 CREATE INDEX 语句。
     * <p>
     * 索引名与每个索引列都经过 {@link SqlIdentifiers#requireValid} 白名单校验后再引用：
     * 索引定义来自 JSON/管理端，若直接拼接即可注入任意 DDL。索引名缺省时按
     * {@code idx_/uk_ + 表名 + 列名} 生成稳定名称，兼容可选的 indexName。
     * </p>
     *
     * @param sb         输出缓冲
     * @param schema     所属表 Schema（用于校验索引列存在）
     * @param index      索引定义
     * @param quotedTable 已引用的表名
     * @param dialect    SQL方言
     */
    private static void appendCreateIndex(
            StringBuilder sb, TableSchema schema, IndexSchema index, String quotedTable, SqlDialect dialect) {
        String indexName = resolveIndexName(schema.getTableName(), index);
        List<String> columns = validateIndexColumns(schema, index);
        sb.append("CREATE ")
                .append(index.isUnique() ? "UNIQUE " : "")
                .append("INDEX ")
                .append(dialect == SqlDialect.POSTGRESQL ? "IF NOT EXISTS " : "")
                .append(quoteIdentifier(indexName, dialect))
                .append(" ON ")
                .append(quotedTable)
                .append("(")
                .append(columns.stream()
                        .map(c -> quoteIdentifier(c, dialect)
                                + (sortOrder(index, c) == IndexSchema.SortOrder.DESC ? " DESC" : ""))
                        .collect(Collectors.joining(", ")))
                .append(")");
        if (index.getPredicate() != null) {
            sb.append(" WHERE ").append(SchemaPredicateValidator.renderPostgres(schema, index.getPredicate()));
        }
        sb.append(";\n");
    }

    /**
     * 追加一条 DROP INDEX 语句（MySQL 与 PostgreSQL 语法不同）。
     *
     * @param sb          输出缓冲
     * @param index       索引定义
     * @param rawTableName 原始表名（未命名索引需要用它还原自动索引名）
     * @param quotedTable 已引用的表名
     * @param dialect     SQL方言
     */
    private static void appendDropIndex(
            StringBuilder sb, IndexSchema index, String rawTableName, String quotedTable, SqlDialect dialect) {
        String indexName = resolveIndexName(rawTableName, index);
        if (dialect == SqlDialect.MYSQL) {
            sb.append("DROP INDEX ")
                    .append(quoteIdentifier(indexName, dialect))
                    .append(" ON ")
                    .append(quotedTable)
                    .append(";\n");
        } else {
            sb.append("DROP INDEX IF EXISTS ")
                    .append(quoteIdentifier(indexName, dialect))
                    .append(";\n");
        }
    }

    /**
     * 解析索引名：显式名称必须合法；缺省时按表名与列名生成稳定名称（≤63 字符）。
     *
     * @param tableName 表名，可为 null（仅删除旧索引时不需要）
     * @param index     索引定义
     * @return 合法索引名
     */
    private static String resolveIndexName(String tableName, IndexSchema index) {
        String explicit = index.getIndexName();
        if (explicit != null && !explicit.isBlank()) {
            return SqlIdentifiers.requireValid(explicit.trim(), "索引名");
        }
        List<String> columns = index.getColumns();
        if (columns == null || columns.isEmpty()) {
            throw new IllegalArgumentException("索引名与索引列不能同时为空");
        }
        StringBuilder base = new StringBuilder(index.isUnique() ? "uk_" : "idx_");
        if (tableName != null) {
            base.append(tableName).append('_');
        }
        base.append(columns.stream()
                .map(c -> c == null ? "" : c.trim().toLowerCase(Locale.ROOT))
                .collect(Collectors.joining("_")));
        String name = base.toString();
        if (name.length() > 60) {
            // hashCode 可能为负；使用无符号十六进制，后缀仍只包含合法标识符字符。
            name = name.substring(0, 51) + "_" + Integer.toUnsignedString(name.hashCode(), 16);
        }
        return SqlIdentifiers.requireValid(name, "索引名");
    }

    /**
     * 校验索引列非空、合法且确实存在于表字段中。
     *
     * @param schema 表 Schema
     * @param index  索引定义
     * @return 校验后的列名列表
     */
    private static List<String> validateIndexColumns(TableSchema schema, IndexSchema index) {
        if (index.getColumns() == null || index.getColumns().isEmpty()) {
            throw new IllegalArgumentException("索引 " + index.getIndexName() + " 缺少索引列");
        }
        List<String> validColumns = schema.getFields().stream()
                .map(FieldSchema::getColumnName)
                .filter(Objects::nonNull)
                .collect(Collectors.toList());
        List<String> columns = new ArrayList<>(index.getColumns().size());
        for (String raw : index.getColumns()) {
            String column = SqlIdentifiers.requireValid(raw == null ? null : raw.trim(), "索引列");
            if (!validColumns.contains(column)) {
                throw new IllegalArgumentException("索引列不存在: " + column);
            }
            columns.add(column);
        }
        return columns;
    }

    /**
     * 索引变更签名：唯一性 + 列顺序。名称相同但签名不同视为需要重建。
     *
     * @param index 索引定义
     * @return 签名
     */
    public static String indexSignature(TableSchema schema, IndexSchema index) {
        SchemaPredicateValidator.validateSchema(schema);
        return (index.isUnique() ? "U:" : "N:")
                + index.getColumns().stream()
                        .map(c -> c + ":" + sortOrder(index, c))
                        .collect(Collectors.joining(","))
                + ";P:"
                + (index.getPredicate() == null
                        ? ""
                        : SchemaPredicateValidator.canonicalPredicate(schema, index.getPredicate()));
    }

    public static String resolveIndexNameForCatalog(String tableName, IndexSchema index) {
        return resolveIndexName(tableName, index);
    }

    public static IndexSchema.SortOrder sortOrder(IndexSchema index, String column) {
        return index.getColumnOrders() == null
                ? IndexSchema.SortOrder.ASC
                : index.getColumnOrders().getOrDefault(column, IndexSchema.SortOrder.ASC);
    }

    private static void validateDialect(TableSchema schema, SqlDialect dialect) {
        if (dialect != SqlDialect.MYSQL) return;
        if (schema.getIndexes() != null
                && schema.getIndexes().stream().anyMatch(index -> index.getPredicate() != null)) {
            throw new IllegalArgumentException("DIALECT_UNSUPPORTED: MySQL does not support partial indexes");
        }
        for (FieldSchema field : schema.getFields()) {
            if (field.getScale() != null && field.getScale() > 30) {
                throw new IllegalArgumentException(
                        "DIALECT_UNSUPPORTED: MySQL decimal scale exceeds 30: " + field.getColumnName());
            }
        }
    }

    /**
     * 按索引名建立索引映射；未命名索引使用与建表一致的自动名称作为键。
     *
     * @param schema 表 Schema
     * @return 有序索引映射
     */
    private static Map<String, IndexSchema> indexesByName(TableSchema schema) {
        Map<String, IndexSchema> result = new LinkedHashMap<>();
        if (schema.getIndexes() == null) {
            return result;
        }
        for (IndexSchema index : schema.getIndexes()) {
            result.put(resolveIndexName(schema.getTableName(), index), index);
        }
        return result;
    }

    /**
     * 按方言引用标识符：MySQL 用反引号，PostgreSQL 用双引号。
     *
     * @param name    合法标识符
     * @param dialect SQL方言
     * @return 引用后的标识符
     */
    private static String quoteIdentifier(String name, SqlDialect dialect) {
        if (dialect == SqlDialect.MYSQL) {
            return "`" + name.replace("`", "``") + "`";
        }
        return SqlIdentifiers.quote(name);
    }

    /**
     * 构建单个字段的列定义
     *
     * @param field   字段Schema
     * @param dialect SQL方言
     * @return 列定义（含缩进）
     */
    private static String buildColumnDef(FieldSchema field, SqlDialect dialect) {
        StringBuilder col = new StringBuilder();
        boolean primaryKey = Boolean.TRUE.equals(field.getIsPrimaryKey());
        boolean autoIncrement = Boolean.TRUE.equals(field.getIsAutoIncrement());

        SqlIdentifiers.requireValid(field.getColumnName(), "列名");
        col.append("    ")
                .append(quoteIdentifier(field.getColumnName(), dialect))
                .append(" ");
        col.append(getSqlType(field, dialect, autoIncrement));
        if (autoIncrement && dialect == SqlDialect.MYSQL) {
            col.append(" AUTO_INCREMENT");
        }
        if (primaryKey) {
            col.append(" PRIMARY KEY");
        } else if (Boolean.TRUE.equals(field.getIsRequired())) {
            col.append(" NOT NULL");
        }
        // 自增列（SERIAL/AUTO_INCREMENT）自带序列默认值，不再追加 DEFAULT
        if (field.getDefaultValue() != null && !(autoIncrement && dialect == SqlDialect.POSTGRESQL)) {
            col.append(" DEFAULT ").append(formatDefaultValue(field.getDefaultValue(), dialect));
        }
        if (dialect == SqlDialect.MYSQL && hasText(field.getComment())) {
            col.append(" COMMENT '")
                    .append(escapeSqlLiteral(field.getComment()))
                    .append("'");
        }
        return col.toString();
    }

    /**
     * 构建自动补充的 id 主键列定义
     *
     * @param dialect SQL方言
     * @return 列定义（含缩进）
     */
    private static String buildDefaultIdColumnDef(SqlDialect dialect) {
        if (dialect == SqlDialect.MYSQL) {
            return "    id BIGINT AUTO_INCREMENT PRIMARY KEY COMMENT '主键ID'";
        }
        return "    id BIGSERIAL PRIMARY KEY";
    }

    /**
     * 格式化DEFAULT子句的默认值
     * <p>
     * 数字原样输出；TRUE/FALSE/NULL/CURRENT_TIMESTAMP等关键字原样输出（MySQL下转为1/0）；
     * 其余按字符串字面量加单引号并转义。
     * </p>
     *
     * @param value   原始默认值
     * @param dialect SQL方言
     * @return 可直接拼在 DEFAULT 之后的内容
     */
    private static String formatDefaultValue(String value, SqlDialect dialect) {
        String v = value.trim();
        if (v.isEmpty()) {
            return "''";
        }
        if (v.matches("-?\\d+(\\.\\d+)?")) {
            return v;
        }
        String upper = v.toUpperCase(Locale.ROOT);
        if ("TRUE".equals(upper) || "FALSE".equals(upper)) {
            return dialect == SqlDialect.MYSQL ? ("TRUE".equals(upper) ? "1" : "0") : upper;
        }
        if ("NULL".equals(upper)
                || "CURRENT_TIMESTAMP".equals(upper)
                || "CURRENT_DATE".equals(upper)
                || "CURRENT_TIME".equals(upper)
                || "NOW()".equals(upper)) {
            return upper;
        }
        if (v.length() >= 2 && v.startsWith("'") && v.endsWith("'")) {
            // 形如 'abc' 的默认值：剥掉外层引号、还原 '' 转义后重新转义。
            // 旧实现原样返回，攻击者可用 'x'; DROP TABLE ...; --' 从默认值字段注入任意 DDL。
            String inner = v.substring(1, v.length() - 1).replace("''", "'");
            return "'" + escapeSqlLiteral(inner) + "'";
        }
        return "'" + escapeSqlLiteral(v) + "'";
    }

    /**
     * 生成表与字段的注释SQL
     * <p>
     * 输出标准SQL的 COMMENT ON 语句：
     * <ul>
     *   <li>COMMENT ON TABLE &lt;table&gt; IS '&lt;tableComment&gt;';</li>
     *   <li>COMMENT ON COLUMN &lt;table&gt;.&lt;column&gt; IS '&lt;comment&gt;';</li>
     * </ul>
     * 注释为空的字段跳过；注释中的单引号按SQL标准转义为两个单引号。
     * </p>
     *
     * @param schema             表Schema定义
     * @param withDefaultIdColumn 是否包含自动补充的 id 主键列注释
     * @return 注释SQL（无注释时返回空串）
     */
    private static String generateTableCommentSql(TableSchema schema, boolean withDefaultIdColumn) {
        StringBuilder sb = new StringBuilder();
        SqlIdentifiers.requireValid(schema.getTableName(), "表名");
        String tableName = SqlIdentifiers.quote(schema.getTableName());

        if (!hasText(schema.getTableComment())
                && !withDefaultIdColumn
                && schema.getFields().stream().noneMatch(f -> hasText(f.getComment()))) {
            return "";
        }

        sb.append("\n-- 表与字段注释\n");
        if (hasText(schema.getTableComment())) {
            sb.append("COMMENT ON TABLE ")
                    .append(tableName)
                    .append(" IS '")
                    .append(escapeSqlLiteral(schema.getTableComment()))
                    .append("';\n");
        }
        if (withDefaultIdColumn) {
            sb.append("COMMENT ON COLUMN ").append(tableName).append(".id IS '主键ID';\n");
        }
        for (FieldSchema field : schema.getFields()) {
            if (field.getColumnName() == null) {
                continue;
            }
            if (hasText(field.getComment())) {
                sb.append("COMMENT ON COLUMN ")
                        .append(tableName)
                        .append(".")
                        .append(SqlIdentifiers.quote(field.getColumnName()))
                        .append(" IS '")
                        .append(escapeSqlLiteral(field.getComment()))
                        .append("';\n");
            }
        }

        return sb.toString();
    }

    /**
     * 生成单个字段的注释SQL（注释为空时生成 IS NULL 以清除已有注释）
     *
     * @param tableName 表名
     * @param field     字段Schema
     * @return COMMENT ON COLUMN 语句
     */
    private static String generateColumnCommentSql(String tableName, FieldSchema field) {
        SqlIdentifiers.requireValid(tableName, "表名");
        SqlIdentifiers.requireValid(field.getColumnName(), "列名");
        StringBuilder sb = new StringBuilder();
        sb.append("COMMENT ON COLUMN ")
                .append(SqlIdentifiers.quote(tableName))
                .append(".")
                .append(SqlIdentifiers.quote(field.getColumnName()));
        if (hasText(field.getComment())) {
            sb.append(" IS '").append(escapeSqlLiteral(field.getComment())).append("'");
        } else {
            sb.append(" IS NULL");
        }
        return sb.append(";\n").toString();
    }

    /**
     * 判断字符串是否有实际内容
     *
     * @param str 待判断字符串
     * @return 非null且非空白时返回true
     */
    private static boolean hasText(String str) {
        return str != null && !str.isBlank();
    }

    /**
     * 转义SQL字符串字面量中的单引号
     *
     * @param value 原始字符串
     * @return 转义后的字符串
     */
    private static String escapeSqlLiteral(String value) {
        return value.replace("'", "''");
    }

    /**
     * 将JDBC类型映射为指定方言的SQL类型
     * <p>
     * 默认VARCHAR长度为255，DECIMAL/NUMERIC精度为(10,2)。
     * </p>
     *
     * @param field         字段Schema
     * @param dialect       SQL方言
     * @param autoIncrement 是否自增主键（PostgreSQL下映射为 SERIAL / BIGSERIAL）
     * @return SQL类型字符串
     */
    private static String getSqlType(FieldSchema field, SqlDialect dialect, boolean autoIncrement) {
        String type = getSqlType(field, dialect);
        if (autoIncrement && dialect == SqlDialect.POSTGRESQL) {
            return switch (type) {
                case "BIGINT" -> "BIGSERIAL";
                case "INT" -> "SERIAL";
                case "SMALLINT" -> "SMALLSERIAL";
                default -> type;
            };
        }
        return type;
    }

    /**
     * 将JDBC类型映射为指定方言的SQL类型
     *
     * @param field   字段Schema
     * @param dialect SQL方言
     * @return SQL类型字符串
     */
    private static void appendManagedConstraintNotice(StringBuilder sql, TableSchema schema) {
        if (schema.getManagedConstraints() == null
                || schema.getManagedConstraints().isEmpty()) return;
        sql.append(
                "-- MANAGED_CONSTRAINTS_EXTERNAL: apply the owning Flyway migration; this export is incomplete without it.\n");
        for (TableSchema.ManagedConstraint constraint : schema.getManagedConstraints()) {
            sql.append("-- ")
                    .append(constraint.getName())
                    .append(" [")
                    .append(constraint.getKind())
                    .append("] validator=")
                    .append(constraint.getValidatorId())
                    .append("\n");
        }
    }

    private static String getSqlType(FieldSchema field, SqlDialect dialect) {
        boolean pg = dialect == SqlDialect.POSTGRESQL;
        String jdbcType = field.getJdbcType() == null
                ? "VARCHAR"
                : field.getJdbcType().trim().toUpperCase(Locale.ROOT);
        int length = field.getLength() != null && field.getLength() > 0 ? field.getLength() : 255;
        return switch (jdbcType) {
            case "BIGINT" -> "BIGINT";
            case "INT", "INTEGER" -> "INT";
            case "TINYINT" -> pg ? "SMALLINT" : "TINYINT";
            case "SMALLINT" -> "SMALLINT";
            case "VARCHAR", "LONGVARCHAR", "CHAR" -> "VARCHAR(" + length + ")";
            case "TEXT", "CLOB" -> "TEXT";
            case "TIMESTAMP", "DATETIME" -> pg ? "TIMESTAMP" : "DATETIME";
            case "DATE" -> "DATE";
            case "TIME" -> "TIME";
            case "BOOLEAN", "BIT" -> pg ? "BOOLEAN" : "TINYINT(1)";
            case "DECIMAL", "NUMERIC" ->
                (pg ? "NUMERIC(" : "DECIMAL(")
                        + (field.getPrecision() == null ? 10 : field.getPrecision()) + ","
                        + (field.getScale() == null ? 2 : field.getScale()) + ")";
            case "FLOAT" -> "FLOAT";
            case "DOUBLE" -> pg ? "DOUBLE PRECISION" : "DOUBLE";
            case "VARBINARY" -> pg ? "BYTEA" : "VARBINARY(" + length + ")";
            case "BINARY", "LONGVARBINARY", "BLOB" -> pg ? "BYTEA" : "BLOB";
            default -> "VARCHAR(255)";
        };
    }

    /**
     * 生成表结构变更SQL
     * <p>
     * 对比新旧Schema的差异，生成对应的 ALTER TABLE 语句：
     * <ul>
     *   <li>ADD COLUMN：新增字段</li>
     *   <li>DROP COLUMN：删除字段</li>
     *   <li>MODIFY COLUMN：修改字段类型/约束</li>
     *   <li>COMMENT ON TABLE / COMMENT ON COLUMN：表注释与字段注释变更（含清空注释 IS NULL）</li>
     * </ul>
     * 如果无变更，返回 "-- 无变更"。
     * </p>
     * <p>
     * 仅改注释时只输出 COMMENT ON 语句，不会触发字段类型变更。
     * </p>
     *
     * @param oldSchema 旧Schema定义
     * @param newSchema 新Schema定义
     * @return 变更SQL语句（PostgreSQL方言）
     */
    public static String generateAlterSql(TableSchema oldSchema, TableSchema newSchema) {
        return generateAlterSql(oldSchema, newSchema, SqlDialect.POSTGRESQL);
    }

    /**
     * 生成表结构变更SQL（指定方言）
     * <p>
     * 方言差异：
     * <ul>
     *   <li>MySQL：改列统一走 MODIFY COLUMN（注释内联在其中）</li>
     *   <li>PostgreSQL：拆分为 ALTER COLUMN TYPE / SET NOT NULL / SET DEFAULT / COMMENT ON COLUMN</li>
     * </ul>
     * </p>
     *
     * @param oldSchema 旧Schema定义
     * @param newSchema 新Schema定义
     * @param dialect   SQL方言，为空时按PostgreSQL处理
     * @return 变更SQL语句
     */
    public static String generateAlterSql(TableSchema oldSchema, TableSchema newSchema, SqlDialect dialect) {
        SqlDialect db = dialect == null ? SqlDialect.POSTGRESQL : dialect;
        SchemaPredicateValidator.validateSchema(oldSchema);
        SchemaPredicateValidator.validateSchema(newSchema);
        validateDialect(oldSchema, db);
        validateDialect(newSchema, db);
        StringBuilder sb = new StringBuilder();
        SqlIdentifiers.requireValid(newSchema.getTableName(), "表名");
        String rawTableName = newSchema.getTableName();
        String tableName = quoteIdentifier(rawTableName, db);
        appendManagedConstraintNotice(sb, newSchema);
        if (!Objects.equals(oldSchema.getManagedConstraints(), newSchema.getManagedConstraints())) {
            appendManagedConstraintNotice(sb, oldSchema);
        }

        List<String> oldColumnNames =
                oldSchema.getFields().stream().map(FieldSchema::getColumnName).collect(Collectors.toList());
        List<String> newColumnNames =
                newSchema.getFields().stream().map(FieldSchema::getColumnName).collect(Collectors.toList());

        // 1. 表注释变更
        if (!Objects.equals(blankToNull(oldSchema.getTableComment()), blankToNull(newSchema.getTableComment()))) {
            if (db == SqlDialect.MYSQL) {
                sb.append("ALTER TABLE ")
                        .append(tableName)
                        .append(" COMMENT = '")
                        .append(
                                hasText(newSchema.getTableComment())
                                        ? escapeSqlLiteral(newSchema.getTableComment())
                                        : "")
                        .append("';\n");
            } else {
                sb.append("COMMENT ON TABLE ").append(tableName);
                if (hasText(newSchema.getTableComment())) {
                    sb.append(" IS '")
                            .append(escapeSqlLiteral(newSchema.getTableComment()))
                            .append("'");
                } else {
                    sb.append(" IS NULL");
                }
                sb.append(";\n");
            }
        }

        // 2. 新增字段
        for (FieldSchema newField : newSchema.getFields()) {
            if (!oldColumnNames.contains(newField.getColumnName())) {
                sb.append("ALTER TABLE ")
                        .append(tableName)
                        .append(" ADD COLUMN ")
                        .append(buildColumnDef(newField, db).trim())
                        .append(";\n");
                if (db == SqlDialect.POSTGRESQL && hasText(newField.getComment())) {
                    sb.append(generateColumnCommentSql(rawTableName, newField));
                }
            }
        }

        // 3. 删除字段
        for (FieldSchema oldField : oldSchema.getFields()) {
            if (!newColumnNames.contains(oldField.getColumnName())) {
                sb.append("ALTER TABLE ")
                        .append(tableName)
                        .append(" DROP COLUMN ")
                        .append(quoteIdentifier(oldField.getColumnName(), db))
                        .append(";\n");
            }
        }

        // 4. 修改字段
        for (FieldSchema newField : newSchema.getFields()) {
            FieldSchema oldField = oldSchema.getFields().stream()
                    .filter(f -> f.getColumnName().equals(newField.getColumnName()))
                    .findFirst()
                    .orElse(null);
            if (oldField == null || fieldsEqual(oldField, newField)) {
                continue;
            }
            boolean typeChanged = !typeEqual(oldField, newField);
            boolean requiredChanged = !Objects.equals(
                    Boolean.TRUE.equals(oldField.getIsRequired()), Boolean.TRUE.equals(newField.getIsRequired()));
            boolean defaultChanged =
                    !Objects.equals(blankToNull(oldField.getDefaultValue()), blankToNull(newField.getDefaultValue()));
            boolean commentChanged =
                    !Objects.equals(blankToNull(oldField.getComment()), blankToNull(newField.getComment()));

            if (db == SqlDialect.MYSQL) {
                // MySQL：注释内联在列定义中，任何变化都用 MODIFY COLUMN 重定义
                sb.append("ALTER TABLE ")
                        .append(tableName)
                        .append(" MODIFY COLUMN ")
                        .append(buildColumnDef(newField, db).trim())
                        .append(";\n");
                continue;
            }
            if (typeChanged) {
                sb.append("ALTER TABLE ")
                        .append(tableName)
                        .append(" ALTER COLUMN ")
                        .append(quoteIdentifier(newField.getColumnName(), db))
                        .append(" TYPE ")
                        .append(getSqlType(newField, db, Boolean.TRUE.equals(newField.getIsAutoIncrement())))
                        .append(";\n");
            }
            if (requiredChanged) {
                sb.append("ALTER TABLE ")
                        .append(tableName)
                        .append(" ALTER COLUMN ")
                        .append(quoteIdentifier(newField.getColumnName(), db))
                        .append(Boolean.TRUE.equals(newField.getIsRequired()) ? " SET NOT NULL" : " DROP NOT NULL")
                        .append(";\n");
            }
            if (defaultChanged) {
                sb.append("ALTER TABLE ")
                        .append(tableName)
                        .append(" ALTER COLUMN ")
                        .append(quoteIdentifier(newField.getColumnName(), db));
                if (hasText(newField.getDefaultValue())) {
                    sb.append(" SET DEFAULT ").append(formatDefaultValue(newField.getDefaultValue(), db));
                } else {
                    sb.append(" DROP DEFAULT");
                }
                sb.append(";\n");
            }
            if (commentChanged) {
                sb.append(generateColumnCommentSql(rawTableName, newField));
            }
        }

        // 5. 索引差异：删除消失/变化的索引，再创建新增/变化的索引。
        // 旧实现完全忽略 indexes，改 JSON 后建表 SQL 有索引、ALTER SQL 却没有，线上表结构静默漂移。
        Map<String, IndexSchema> oldIndexes = indexesByName(oldSchema);
        Map<String, IndexSchema> newIndexes = indexesByName(newSchema);
        for (Map.Entry<String, IndexSchema> entry : oldIndexes.entrySet()) {
            IndexSchema newIndex = newIndexes.get(entry.getKey());
            IndexSchema oldIndex = entry.getValue();
            boolean changed = newIndex == null
                    || !indexSignature(oldSchema, oldIndex).equals(indexSignature(newSchema, newIndex));
            if (changed) {
                appendDropIndex(sb, oldIndex, rawTableName, tableName, db);
            }
        }
        for (Map.Entry<String, IndexSchema> entry : newIndexes.entrySet()) {
            IndexSchema oldIndex = oldIndexes.get(entry.getKey());
            IndexSchema newIndex = entry.getValue();
            boolean changed = oldIndex == null
                    || !indexSignature(oldSchema, oldIndex).equals(indexSignature(newSchema, newIndex));
            if (changed) {
                appendCreateIndex(sb, newSchema, newIndex, tableName, db);
            }
        }

        return sb.length() > 0 ? sb.toString() : "-- 无变更";
    }

    /**
     * 空白字符串转null（用于比较时忽略空白差异）
     *
     * @param str 原始字符串
     * @return 空白串返回null，否则返回原字符串
     */
    private static String blankToNull(String str) {
        return str == null || str.isBlank() ? null : str;
    }

    /**
     * 比较两个字段的完整定义（类型/必填/默认值/注释）是否相等
     *
     * @param oldField 旧字段
     * @param newField 新字段
     * @return 是否相等
     */
    private static boolean fieldsEqual(FieldSchema oldField, FieldSchema newField) {
        return typeEqual(oldField, newField)
                && Objects.equals(
                        Boolean.TRUE.equals(oldField.getIsRequired()), Boolean.TRUE.equals(newField.getIsRequired()))
                && Objects.equals(blankToNull(oldField.getDefaultValue()), blankToNull(newField.getDefaultValue()))
                && Objects.equals(blankToNull(oldField.getComment()), blankToNull(newField.getComment()));
    }

    /**
     * 比较两个字段的SQL类型（JDBC类型 + 长度）是否相等
     * <p>
     * 不比较主键、自增、Java类型等不影响列定义的属性。
     * </p>
     *
     * @param oldField 旧字段
     * @param newField 新字段
     * @return 是否相等
     */
    private static boolean typeEqual(FieldSchema oldField, FieldSchema newField) {
        String oldType = normalizeType(oldField.getJdbcType());
        String newType = normalizeType(newField.getJdbcType());
        if (!Objects.equals(oldType, newType)) return false;
        if ("DECIMAL".equals(oldType)) {
            return Objects.equals(
                            Objects.requireNonNullElse(oldField.getPrecision(), 10),
                            Objects.requireNonNullElse(newField.getPrecision(), 10))
                    && Objects.equals(
                            Objects.requireNonNullElse(oldField.getScale(), 2),
                            Objects.requireNonNullElse(newField.getScale(), 2));
        }
        return Objects.equals(oldField.getLength(), newField.getLength());
    }

    /**
     * 规范化 JDBC 类型名称：去空白并转大写，避免 {@code varchar} 与 {@code VARCHAR} 被误判为类型变更。
     *
     * @param jdbcType 原始类型
     * @return 规范化后的类型
     */
    private static String normalizeType(String jdbcType) {
        String normalized = jdbcType == null ? null : jdbcType.trim().toUpperCase(Locale.ROOT);
        return "NUMERIC".equals(normalized) ? "DECIMAL" : normalized;
    }

    /**
     * 判断字段生成时是否需要 {@code @TableField}（列名映射或自动填充）。
     *
     * @param field 字段Schema
     * @return 需要返回 true
     */
    private static boolean needsTableField(FieldSchema field) {
        boolean hasColumnName =
                field.getColumnName() != null && !field.getColumnName().equals(field.getFieldName());
        if (hasColumnName) {
            return true;
        }
        if (field.getIsAutoFill() != null) {
            return true;
        }
        String fieldName = field.getFieldName();
        return "createTime".equals(fieldName)
                || "createdAt".equals(fieldName)
                || "updateTime".equals(fieldName)
                || "updatedAt".equals(fieldName);
    }

    /**
     * 判断字段 Java 类型是否为 List 类型（用于按需生成 import）。
     *
     * @param fieldType 字段类型
     * @return List 类型返回 true
     */
    private static boolean isListType(String fieldType) {
        return fieldType != null && (fieldType.startsWith("List<") || fieldType.startsWith("java.util.List<"));
    }

    /**
     * 将类名首字母小写
     * <p>
     * 用于生成Service变量名，如 "User" -> "user"。
     * </p>
     *
     * @param str 原始字符串
     * @return 首字母小写后的字符串
     */
    private static String lowercaseFirst(String str) {
        return str.substring(0, 1).toLowerCase() + str.substring(1);
    }

    /**
     * 判断字段是否为定长/变长字符串类型（需配合 length 生成 @Size 校验）。
     *
     * @param field 字段Schema
     * @return 是否为 VARCHAR / CHAR / LONGVARCHAR
     */
    private static boolean isVarchar(FieldSchema field) {
        String jdbc = field.getJdbcType();
        if (jdbc == null) {
            return false;
        }
        String t = jdbc.trim().toUpperCase(Locale.ROOT);
        return t.equals("VARCHAR") || t.equals("CHAR") || t.equals("LONGVARCHAR");
    }
}
