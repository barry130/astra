package com.astral.schema;

import com.fasterxml.jackson.annotation.JsonAnySetter;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import java.util.List;
import lombok.Data;

/** Restricted expression tree for safe PostgreSQL partial-index predicates. */
@Data
@JsonIgnoreProperties(ignoreUnknown = false)
public class IndexPredicate {
    private Operator op;
    private String column;
    private Literal literal;
    private List<Literal> literals;
    private List<IndexPredicate> items;

    @JsonAnySetter
    public void rejectUnknown(String field, Object value) {
        throw new IllegalArgumentException("Unsupported predicate property: " + field);
    }

    public enum Operator {
        AND,
        EQ,
        IN,
        IS_NULL,
        IS_NOT_NULL
    }

    public enum LiteralType {
        STRING,
        INTEGER,
        DECIMAL,
        BOOLEAN,
        DATE,
        TIME,
        TIMESTAMP
    }

    @Data
    @JsonIgnoreProperties(ignoreUnknown = false)
    public static class Literal {
        private LiteralType type;
        private String value;

        @JsonAnySetter
        public void rejectUnknown(String field, Object value) {
            throw new IllegalArgumentException("Unsupported predicate literal property: " + field);
        }
    }
}
