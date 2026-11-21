package com.dubhehub.agentgateway.metering;

import com.dubhehub.agentgateway.metering.mapper.MeteringReportMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.util.Map;

/**
 * Token 用量上报接收端点（unify-gateway，spec: gateway-identity 计量终态）：
 * POST /internal/metering/report {uid, date, tokens, source}
 * → 同日同源幂等累加（uk_uid_date_source）。
 */
@RestController
@RequestMapping("/internal/metering")
public class MeteringController {

    private static final Logger log = LoggerFactory.getLogger(MeteringController.class);

    private final MeteringReportMapper mapper;

    public MeteringController(MeteringReportMapper mapper) {
        this.mapper = mapper;
    }

    public record ReportRequest(String uid, String date, Long tokens, String source) {}

    @PostMapping("/report")
    public org.springframework.http.ResponseEntity<Map<String, Object>> report(
            @RequestBody ReportRequest body) {
        try {
            validate(body);
            LocalDate date = parseDate(body);
            String source = (body.source() == null || body.source().isBlank())
                    ? "yibot" : body.source();
            mapper.upsertAccumulate(body.uid(), java.sql.Date.valueOf(date),
                    body.tokens(), source);
            log.info("metering report: uid={}, date={}, tokens={}, source={}",
                    body.uid(), date, body.tokens(), source);
            return org.springframework.http.ResponseEntity.ok(Map.of("ok", true));
        } catch (IllegalArgumentException e) {
            return org.springframework.http.ResponseEntity.badRequest()
                    .body(Map.of("ok", false, "error", String.valueOf(e.getMessage())));
        }
    }

    private void validate(ReportRequest body) {
        if (body == null || body.uid() == null || body.uid().isBlank()) {
            throw new IllegalArgumentException("uid 必填");
        }
        if (body.tokens() == null || body.tokens() < 0) {
            throw new IllegalArgumentException("tokens 须为非负整数");
        }
    }

    private LocalDate parseDate(ReportRequest body) {
        try {
            return body.date() == null ? LocalDate.now() : LocalDate.parse(body.date());
        } catch (Exception e) {
            throw new IllegalArgumentException("date 须为 yyyy-MM-dd");
        }
    }
}
