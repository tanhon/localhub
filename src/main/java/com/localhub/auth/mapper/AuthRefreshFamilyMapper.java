package com.localhub.auth.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.localhub.auth.domain.AuthRefreshFamily;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

import java.time.LocalDateTime;

/**
 * 刷新令牌家族表的数据访问接口。
 */
@Mapper
public interface AuthRefreshFamilyMapper extends BaseMapper<AuthRefreshFamily> {

    @Select("""
            SELECT user_id
            FROM auth_refresh_family
            WHERE family_id = #{familyId}
            """)
    @Options(useCache = false, flushCache = Options.FlushCachePolicy.TRUE)
    Long selectUserIdByFamilyId(long familyId);

    @Select("""
            SELECT family_id, user_id, auth_version, expires_at, revoked_at, current_token_hash, created_at, updated_at
            FROM auth_refresh_family
            WHERE family_id = #{familyId}
            FOR UPDATE
            """)
    @Options(useCache = false, flushCache = Options.FlushCachePolicy.TRUE)
    AuthRefreshFamily selectByIdForUpdate(long familyId);

    @Update("""
            UPDATE auth_refresh_family
            SET current_token_hash = #{currentTokenHash}
            WHERE family_id = #{familyId}
            """)
    int updateCurrentTokenHash(
            @Param("familyId") long familyId,
            @Param("currentTokenHash") byte[] currentTokenHash
    );

    @Update("""
            UPDATE auth_refresh_family
            SET revoked_at = #{revokedAt}
            WHERE family_id = #{familyId}
              AND revoked_at IS NULL
            """)
    int revokeFamily(
            @Param("familyId") long familyId,
            @Param("revokedAt") LocalDateTime revokedAt
    );
}
