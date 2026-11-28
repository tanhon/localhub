package com.localhub.user.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.localhub.user.domain.AppUser;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Select;

/**
 * 用户账号的数据访问接口，邮箱查询复用BaseMapper与数据库唯一约束
 */
@Mapper
public interface AppUserMapper extends BaseMapper<AppUser> {

    /**
     *  @return 返回启用账号的当前令牌版本，账号缺失或被禁用时返回 null
     */
    @Select("""
        SELECT auth_version
        FROM app_user
        WHERE id = #{userId}
            AND status = 'ENABLED'
""")
    @Options(useCache = false, flushCache = Options.FlushCachePolicy.TRUE)
    Long selectEnabledAuthVersion(long userId);

    /**
     * 在业务事务中读取当前版本并持有账号共享锁，直至业务事务结束
     */
    @Select("""
            SELECT auth_version
            FROM app_user
            WHERE id = #{userId}
                AND status = 'ENABLED'
            FOR SHARE
            """)
    @Options(useCache = false, flushCache = Options.FlushCachePolicy.TRUE)
    Long selectEnabledAuthVersionForShare(long userId);

}
