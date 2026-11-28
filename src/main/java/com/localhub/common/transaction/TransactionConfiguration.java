package com.localhub.common.transaction;

import org.springframework.boot.transaction.autoconfigure.TransactionManagerCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;

/** 校验加入已有事务时的隔离级别，不替换自动配置的 JDBC 事务管理器 */
@Configuration(proxyBeanMethods = false)
public class TransactionConfiguration {

    /** 防止 READ_COMMITTED 业务入口静默加入其他隔离级别的外层事务 */
    @Bean
    TransactionManagerCustomizer<DataSourceTransactionManager> validateExistingTransactions() {
        return manager -> manager.setValidateExistingTransaction(true);
    }
}
