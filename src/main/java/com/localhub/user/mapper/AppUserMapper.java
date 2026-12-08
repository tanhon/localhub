package com.localhub.user.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.localhub.user.domain.AppUser;
import com.localhub.user.domain.SystemRole;
import com.localhub.user.dto.AdminUserQuery;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.util.List;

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

    /**
     * 在短事务中按主键加共享锁读取完整账号信息，用于刷新令牌签发与轮换核对
     */
    @Select("""
            SELECT id, email, password_hash, display_name, avatar_url, auth_version, system_role, status, created_at, updated_at
            FROM app_user
            WHERE id = #{userId}
            FOR SHARE
            """)
    @Options(useCache = false, flushCache = Options.FlushCachePolicy.TRUE)
    AppUser selectByIdForShare(long userId);

    /**
     * 角色变更事务中按主键加排他锁读取非敏感账号信息
     */
    @Select("""
            SELECT id, email, display_name, avatar_url, auth_version, system_role, status, created_at, updated_at
            FROM app_user
            WHERE id = #{userId}
            FOR UPDATE
            """)
    @Options(useCache = false, flushCache = Options.FlushCachePolicy.TRUE)
    AppUser selectByIdForUpdate(long userId);

    /**
     * 更新用户系统角色，触发器 app_user_auth_version_update 会自动递增 auth_version
     */
    @Update("""
            UPDATE app_user
            SET system_role = #{role}
            WHERE id = #{userId}
            """)
    int updateSystemRole(@Param("userId") long userId, @Param("role") SystemRole role);

    long countForAdmin(@Param("query") AdminUserQuery query);

    List<AppUser> selectPageForAdmin(
            @Param("query") AdminUserQuery query,
            @Param("offset") long offset
    );

}
