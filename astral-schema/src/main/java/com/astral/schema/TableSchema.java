package com.astral.schema;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonAnySetter;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;
import lombok.Data;

/** Table schema metadata used by entity synchronization and DDL generation. */
@Data
@JsonIgnoreProperties(ignoreUnknown = true)
public class TableSchema {
    private String tableName;
    private String tableComment;
    private String moduleName;
    private String className;
    private List<FieldSchema> fields;
    private List<FieldSchema> nonDbFields;
    private List<IndexSchema> indexes;
    private ClockPolicy clockPolicy = ClockPolicy.LEGACY;
    private List<ManagedConstraint> managedConstraints;

    /** Clock semantics for automatically filled timestamp fields. */
    public enum ClockPolicy {
        LEGACY,
        UTC_DATABASE
    }

    /** Non-SQL declaration of constraints enforced by external migrations or validators. */
    @Data
    @JsonIgnoreProperties(ignoreUnknown = false)
    public static class ManagedConstraint {
        private String name;
        private ConstraintKind kind;
        private List<String> columns;

        @JsonProperty("validatorId")
        @JsonAlias("validator")
        private String validatorId;

        @JsonAnySetter
        public void rejectUnknown(String property, Object value) {
            throw new IllegalArgumentException("Unsupported managed constraint property: " + property);
        }
    }

    /** Supported externally managed constraint categories; intentionally excludes raw SQL. */
    public enum ConstraintKind {
        CHECK,
        FOREIGN_KEY,
        DEFERRABLE_UNIQUE,
        DEFERRED_TRIGGER,
        EXCLUSION,
        TRIGGER
    }

    /** Gets the entity package name. */
    public String getPackageName() {
        return "com.astral.dao.entity";
    }

    /** Gets the mapper package name. */
    public String getMapperPackageName() {
        return "com.astral.dao.mapper";
    }

    /** Gets the service package name. */
    public String getServicePackageName() {
        return "com.astral.server.service";
    }

    /** Gets the controller package name. */
    public String getControllerPackageName() {
        return "com.astral.server.controller";
    }
}
