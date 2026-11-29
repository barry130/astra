package com.astral.dao.mapper;

import com.astral.dao.entity.JobResource;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Param;

/** Persistence mapper for job_resource; identifiers and timestamps use the host fill handler. */
public interface JobResourceMapper extends BaseMapper<JobResource> {
    /** An existing shared resource keeps its operator-managed limits. ID/time fill still runs for e. */
    @Insert("""
            INSERT INTO job_resource(id,resource_key,kind,max_concurrent,rate_capacity,rate_per_minute,tokens,
              refilled_at,enabled,version,create_by,update_by,create_time,update_time)
            VALUES(#{e.id},#{e.resourceKey},#{e.kind},#{e.maxConcurrent},#{e.rateCapacity},#{e.ratePerMinute},
              #{e.tokens},#{e.refilledAt},COALESCE(#{e.enabled},TRUE),COALESCE(#{e.version},1),#{e.createBy},
              #{e.updateBy},#{e.createTime},#{e.updateTime}) ON CONFLICT(resource_key) DO NOTHING
            """)
    int insertIfAbsent(@Param("e") JobResource resource);
}
