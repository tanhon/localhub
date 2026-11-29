package com.localhub.hotreservation.messaging;

import com.localhub.hotreservation.domain.HotCommand;
import com.localhub.hotreservation.dto.HotCommandRequest;
import com.rabbitmq.stream.Message;
import com.rabbitmq.stream.MessageBuilder;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.json.JsonMapper;

import java.util.Map;

/** 定义 Stream 消息属性、JSON 内容及读取时的格式校验。 */
final class HotCommandCodec {
    private final JsonMapper json;

    HotCommandCodec(JsonMapper json) {
        this.json = json;
    }

    /** 把原命令写入 JSON 消息体，同时保留申请号、代次和类型属性，供坏消息关联。 */
    Message encode(MessageBuilder builder, HotCommand command) {
        builder.applicationProperties()
                .entry("requestId", command.requestId())
                .entry("generation", command.generation())
                .entry("type", command.type().name());
        return builder.addData(json.writeValueAsBytes(command)).build();
    }

    /** 校验消息体、场次、申请号及消息属性是否一致。格式或参数失配时返回 null，交由坏消息路径处理。 */
    HotCommand decode(long id, Message message, CommandIdentity identity) {
        try {
            HotCommand command = json.readValue(message.getBodyAsBinary(), HotCommand.class);

            if (command == null || command.sessionId() != id || command.generation() <= 0
                    || command.type() == null || !HotCommandRequest.validRequestId(command.requestId())
                    || (identity.present() && !identity.matches(command))) return null;

            if (command.type() == HotCommand.Kind.MAINTAIN || command.type() == HotCommand.Kind.BARRIER)
                return command.userId() == 0 ? command : null;

            boolean requiresTarget = command.type() == HotCommand.Kind.LEAVE_WAITLIST
                    || command.type() == HotCommand.Kind.CANCEL_RESERVATION;

            if (command.userId() <= 0 || command.admittedAt() <= 0 || command.publishBefore() < command.admittedAt()
                    || requiresTarget == (command.targetId() == null)
                    || (command.targetId() != null && command.targetId() <= 0)) return null;

            return command;
        } catch (JacksonException | IllegalArgumentException | IllegalStateException | ClassCastException malformed) {
            return null;
        }
    }

    /** 从 Stream 应用属性读取的申请身份，即使消息体损坏也可用于关联原申请。 */
    record CommandIdentity(String requestId, long generation, String type) {
        /** 按类型读取应用属性，并校验申请号格式。缺失或非法属性记为空或零。 */
        static CommandIdentity from(Map<String, Object> properties) {
            if (properties == null) return new CommandIdentity(null, 0, null);
            Object request = properties.get("requestId");
            Object generation = properties.get("generation");
            Object type = properties.get("type");
            return new CommandIdentity(
                    request instanceof String id && HotCommandRequest.validRequestId(id) ? id : null,
                    generation instanceof Long value ? value : 0,
                    type instanceof String name ? name : null);
        }

        /** 申请号有效且代次为正时，属性具备关联原申请的基本信息。 */
        boolean present() {
            return requestId != null && generation > 0;
        }

        /** 匹配申请号与代次。消息属性提供命令类型时，同时比对类型。 */
        boolean matches(HotCommand command) {
            return generation == command.generation() && requestId.equals(command.requestId())
                    && (type == null || type.equals(command.type().name()));
        }

        /** 屏障和维护控制消息不回查用户申请。其余具备身份的消息可以尝试关联 Redis。 */
        boolean isUserRequest() {
            return present() && !"BARRIER".equals(type) && !"MAINTAIN".equals(type);
        }
    }
}
