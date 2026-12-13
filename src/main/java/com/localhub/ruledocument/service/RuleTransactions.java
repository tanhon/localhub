package com.localhub.ruledocument.service;

import com.localhub.common.exception.BusinessException;
import com.localhub.common.exception.ErrorCode;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.function.Supplier;

@Component
public class RuleTransactions {
    private final TransactionTemplate template;

    public RuleTransactions(PlatformTransactionManager manager) {
        template = new TransactionTemplate(manager);
        template.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        template.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    public <T> T run(Supplier<T> work) {
        return template.execute(status -> work.get());
    }

    static void changed(int count) {
        if (count != 1) throw new IllegalStateException("规则状态更新行数异常");
    }

    static <T> T required(T result) {
        if (result == null) throw new BusinessException(ErrorCode.NOT_FOUND, "规则文档、版本或任务不存在");
        return result;
    }

    static void sameRequest(String expected, String digest) {
        if (!expected.equals(digest)) throw new BusinessException(ErrorCode.CONFLICT, "请求标识已用于其他参数");
    }
}
