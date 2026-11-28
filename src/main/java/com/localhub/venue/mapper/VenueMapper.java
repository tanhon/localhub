package com.localhub.venue.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.localhub.venue.domain.Venue;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Options;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;

/**
 * 场馆数据访问接口
 */
@Mapper
public interface VenueMapper extends BaseMapper<Venue> {
    /** 场馆档案修改使用排他锁，必须在任何活动锁之前取得 */
    @Options(flushCache = Options.FlushCachePolicy.TRUE, useCache = false)
    @Select("""
            SELECT
                id,
                name,
                city,
                district,
                address,
                description,
                contact_phone AS contactPhone,
                status,
                created_at AS createdAt,
                updated_at AS updatedAt
            FROM venue
            WHERE id = #{id}
            FOR UPDATE
            """)
    Venue selectByIdForUpdate(@Param("id") Long id);

    /** 发布和换场馆只读取场馆，使用共享锁保护资料，避免彼此不必要地串行 */
    @Options(flushCache = Options.FlushCachePolicy.TRUE, useCache = false)
    @Select("""
            SELECT
                id,
                name,
                city,
                district,
                address,
                description,
                contact_phone AS contactPhone,
                status,
                created_at AS createdAt,
                updated_at AS updatedAt
            FROM venue
            WHERE id = #{id}
            FOR SHARE
            """)
    Venue selectByIdForShare(@Param("id") Long id);

    /** 持有场馆锁后检查引用，不锁活动行，避免形成反向等待 */
    @Select("""
            SELECT
                EXISTS (
                    SELECT
                        1
                    FROM activity
                    WHERE venue_id = #{id}
                        AND status = 'PUBLISHED'
                )
            """)
    boolean hasPublishedReferences(@Param("id") Long id);

    /** 更新场馆资料和公开详情所用的资料版本，允许清空区县和介绍。 */
    @Update("""
            UPDATE venue
            SET name = #{venue.name},
                city = #{venue.city},
                district = #{venue.district,jdbcType=VARCHAR},
                address = #{venue.address},
                description = #{venue.description,jdbcType=LONGVARCHAR},
                contact_phone = #{venue.contactPhone},
                updated_at = GREATEST(CURRENT_TIMESTAMP(3), TIMESTAMPADD(MICROSECOND, 1000, updated_at))
            WHERE id = #{venue.id}
            """)
    int updateDetails(@Param("venue") Venue venue);

    /** 停用场馆并推进资料版本。 */
    @Update("""
            UPDATE venue
            SET status = 'DISABLED',
                updated_at = GREATEST(CURRENT_TIMESTAMP(3), TIMESTAMPADD(MICROSECOND, 1000, updated_at))
            WHERE id = #{id}
            """)
    int disableById(@Param("id") Long id);
}
