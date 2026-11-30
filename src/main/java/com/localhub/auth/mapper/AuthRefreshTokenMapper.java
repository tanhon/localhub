package com.localhub.auth.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.localhub.auth.domain.AuthRefreshToken;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Select;

/**
 * 刷新令牌历史哈希表的数据访问接口。
 */
@Mapper
public interface AuthRefreshTokenMapper extends BaseMapper<AuthRefreshToken> {

    @Select("""
            SELECT family_id
            FROM auth_refresh_token
            WHERE token_hash = #{tokenHash}
            """)
    @Options(useCache = false, flushCache = Options.FlushCachePolicy.TRUE)
    Long selectFamilyIdByTokenHash(byte[] tokenHash);
}
