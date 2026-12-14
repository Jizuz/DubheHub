package com.dubhehub.agentgateway.mapper;

import com.dubhehub.agentgateway.flow.entity.FlowRuleEntity;
import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;

/** t_flow_rule 数据访问（软删保留审计线索，对齐策略表惯例）。 */
@Mapper
public interface FlowRuleMapper {

    @Insert("INSERT INTO t_flow_rule (rule_key, rule_type, subject_type, "
            + "subject_id, rule_value, status) VALUES (#{ruleKey}, "
            + "#{ruleType}, #{subjectType}, #{subjectId}, #{ruleValue}, "
            + "COALESCE(#{status}, 1))")
    @Options(useGeneratedKeys = true, keyProperty = "id")
    int insert(FlowRuleEntity entity);

    @Update("UPDATE t_flow_rule SET rule_key = #{ruleKey}, "
            + "rule_type = #{ruleType}, subject_type = #{subjectType}, "
            + "subject_id = #{subjectId}, rule_value = #{ruleValue} "
            + "WHERE id = #{id} AND status = 1")
    int updateById(FlowRuleEntity entity);

    @Update("UPDATE t_flow_rule SET status = 0 WHERE id = #{id} "
            + "AND status = 1")
    int softDeleteById(@Param("id") long id);

    @Select("SELECT id, rule_key, rule_type, subject_type, subject_id, "
            + "rule_value, status FROM t_flow_rule WHERE id = #{id}")
    FlowRuleEntity selectById(@Param("id") long id);

    @Select("SELECT id, rule_key, rule_type, subject_type, subject_id, "
            + "rule_value, status FROM t_flow_rule WHERE status = 1 "
            + "ORDER BY id ASC")
    List<FlowRuleEntity> listActive();
}
