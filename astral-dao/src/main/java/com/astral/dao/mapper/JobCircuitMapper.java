package com.astral.dao.mapper;

import com.astral.dao.entity.JobCircuit;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Param;

/** Persistence mapper for job_circuit; identifiers and timestamps use the host fill handler. */
public interface JobCircuitMapper extends BaseMapper<JobCircuit> {
    @Insert("""
            INSERT INTO job_circuit(id,circuit_key,owner_namespace,scope_kind,scope_ref,definition_id,cycle_epoch,state,
              consecutive_failures,success_count,policy_snapshot_json,policy_version,version,create_time,update_time)
            VALUES(#{e.id},#{e.circuitKey},#{owner},#{kind},#{scopeRef},#{definitionId},1,'CLOSED',0,0,
              #{e.policySnapshotJson},1,1,#{e.createTime},#{e.updateTime}) ON CONFLICT(circuit_key) DO NOTHING
            """)
    int insertOwned(
            @Param("e") JobCircuit circuit,
            @Param("owner") String owner,
            @Param("kind") String kind,
            @Param("scopeRef") String scopeRef,
            @Param("definitionId") Long definitionId);
}
