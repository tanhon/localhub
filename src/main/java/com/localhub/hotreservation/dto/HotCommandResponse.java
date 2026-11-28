package com.localhub.hotreservation.dto;

/** ACCEPTED 表示日志已确认；UNKNOWN 表示结果待核实，不能换申请号再次抢占。 */
public record HotCommandResponse(String requestId, String status, Long businessId, String reason) {
}
