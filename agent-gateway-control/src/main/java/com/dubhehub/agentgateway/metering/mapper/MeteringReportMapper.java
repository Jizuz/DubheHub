package com.dubhehub.agentgateway.metering.mapper;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;

import java.sql.Date;

/** t_metering_report 数据访问（同日同源幂等累加，unify-gateway）。 */
@Mapper
public interface MeteringReportMapper {

    @Insert("INSERT INTO t_metering_report (uid, report_date, tokens, source) "
            + "VALUES (#{uid}, #{reportDate}, #{tokens}, #{source}) "
            + "ON DUPLICATE KEY UPDATE tokens = tokens + VALUES(tokens)")
    int upsertAccumulate(@Param("uid") String uid,
                         @Param("reportDate") Date reportDate,
                         @Param("tokens") long tokens,
                         @Param("source") String source);
}
