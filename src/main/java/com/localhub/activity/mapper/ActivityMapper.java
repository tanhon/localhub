package com.localhub.activity.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.localhub.activity.domain.Activity;
import com.localhub.activity.dto.AdminActivityQuery;
import com.localhub.activity.dto.UpdateActivityRequest;
import com.localhub.activity.mapper.model.AdminActivityListRow;
import com.localhub.activity.mapper.model.PublicActivityDetailRow;
import com.localhub.activity.mapper.model.PublicActivityListRow;
import com.localhub.activity.mapper.model.PublicActivityLiveRow;
import com.localhub.activity.mapper.model.PublicActivitySearchCriteria;
import org.apache.ibatis.annotations.*;

import java.time.LocalDateTime;
import java.util.List;

/**
 * 活动数据访问接口
 */
@Mapper
public interface ActivityMapper extends BaseMapper<Activity> {

	/**
	 * 活动级写操作先取得排他锁，取得后才能读取或修改该活动的场次
	 */
	@Options(flushCache = Options.FlushCachePolicy.TRUE, useCache = false)
	@Select("""
            SELECT
                id,
                category_id AS categoryId,
                venue_id AS venueId,
                creator_id AS creatorId,
                title,
                summary,
                description,
                cover_url AS coverUrl,
                status,
                published_at AS publishedAt,
                created_at AS createdAt,
                updated_at AS updatedAt
            FROM activity
            WHERE id = #{id}
            FOR UPDATE
            """)
	Activity selectByIdForUpdate(@Param("id") Long id);

	/**
	 * 单场次和参与资格操作先取得共享锁，不得在持有场次锁后调用
	 */
	@Options(flushCache = Options.FlushCachePolicy.TRUE, useCache = false)
	@Select("""
            SELECT
                id,
                category_id AS categoryId,
                venue_id AS venueId,
                creator_id AS creatorId,
                title,
                summary,
                description,
                cover_url AS coverUrl,
                status,
                published_at AS publishedAt,
                created_at AS createdAt,
                updated_at AS updatedAt
            FROM activity
            WHERE id = #{id}
            FOR SHARE
            """)
	Activity selectByIdForShare(@Param("id") Long id);

	/**
	 * 仅更新请求提供的可编辑字段，且数据库状态必须仍与读取时一致
	 *
	 * <p>不写回状态、创建者和发布时间，避免旧实体覆盖并发发布或取消的结果</p>
	 * 封面是否更新依据请求判断，允许将规范化后的空封面写成SQL NULL
	 *
	 * @param activity 已完成规范化的活动信息，status保留读取时的状态
	 * @param request  本次提供的字段，用于区分未传与主动清除封面
	 * @return 更新成功为1，活动已删除或状态已变化时为0
	 */
	int updateEditableFields(
        @Param("activity") Activity activity,
        @Param("request") UpdateActivityRequest request
);

	/**
	 * 仅将仍为草稿的活动发布，不回写之前读取的基础信息
	 *
	 * @param id  活动ID
	 * @param now 发布时间和更新时间
	 * @return 状态转换成功为1，否则为0
	 */
	@Update("""
            UPDATE activity a
            SET
                status = 'PUBLISHED',
                published_at = #{now},
                updated_at = #{now}
            WHERE id = #{id}
                AND status = 'DRAFT'
                AND EXISTS (
                    SELECT
                        1
                    FROM activity_category c
                    WHERE c.id = a.category_id
                        AND c.status = 'ENABLED'
                )
                AND EXISTS (
                    SELECT
                        1
                    FROM venue v
                    WHERE v.id = a.venue_id
                        AND v.status = 'ENABLED'
                )
            """)
	int publishDraft(
        @Param("id") Long id,
        @Param("now") LocalDateTime now
);

	/**
	 * 仅将仍为已发布的活动取消，不覆盖基础信息和原发布时间
	 *
	 * <p>只保护活动自身状态转换，不能代替调用方对场次和预约的并发协调
	 *
	 * @param id  活动ID
	 * @param now 更新时间
	 * @return 状态转换成功为1，否则为0
	 */
	@Update("""
            UPDATE activity
            SET
                status = 'CANCELLED',
                updated_at = #{now}
            WHERE id = #{id}
                AND status = 'PUBLISHED'
            """)
	int cancelPublished(
        @Param("id") Long id,
        @Param("now") LocalDateTime now
);

	/**
	 * 按草稿状态删除活动
	 *
	 * @param id 活动ID
	 * @return 删除行数
	 */
	@Delete("""
            DELETE FROM activity
            WHERE id = #{id}
                AND status = 'DRAFT'
            """)
	int deleteDraftById(@Param("id") Long id);

	/**
	 * 统计符合管理端查询条件的活动数量
	 *
	 * @param query 管理端查询条件
	 * @return 符合条件的数据总数
	 */
	long countForAdmin(@Param("query") AdminActivityQuery query);

	/**
	 * 分页查询符合管理端条件的活动
	 *
	 * @param query  管理端查询条件
	 * @param offset 数据库查询偏移量
	 * @return 当前页活动数据
	 */
	List<AdminActivityListRow> selectPageForAdmin(
        @Param("query") AdminActivityQuery query,
        @Param("offset") long offset
);

	/**
	 * 统计符合普通用户筛选条件的已发布活动数量
	 *
	 * @param criteria 数据访问层查询条件
	 * @param now 用于判断场次是否仍可展示的时间
	 * @return 符合条件的活动总数
	 */
	long countPublishedForPublic(
        @Param("criteria") PublicActivitySearchCriteria criteria,
        @Param("now") LocalDateTime now
    );

	/**
	 * 分页查询普通用户可见的已发布活动
	 *
	 * @param criteria 数据访问层查询条件
	 * @param offset   数据库查询偏移量
	 * @param now      用于判断场次是否仍可展示的时间
	 * @return 当前页活动数据
	 */
	List<PublicActivityListRow> selectPublishedPageForPublic(
        @Param("criteria") PublicActivitySearchCriteria criteria,
        @Param("offset") long offset,
        @Param("now") LocalDateTime now
    );

	/**
	 * 根据ID查询普通用户可见的已发布活动详情
	 *
	 * @param id 活动ID
	 * @return 已发布活动详情，不存在或未发布时返回null
	 */
	PublicActivityDetailRow selectPublishedDetailById(@Param("id") Long id);

	/**
	 * 查询已发布活动的展示资料版本，供预热任务检查对应缓存键。
	 *
	 * @param id 活动 ID
	 * @return 当前资料版本，活动不存在或未发布时返回 null
	 */
	String selectPublishedDetailVersionById(@Param("id") Long id);

    /**
     * 查询已发布活动的展示资料版本和实时场次。
     * 已发布但没有可见场次时，返回一行，场次 ID 为 null
     *
     * @param id 活动 ID
     * @param now 用于判断场次是否仍可展示的时间
     * @return 活动不存在或未发布时返回空列表
     */
    List<PublicActivityLiveRow> selectPublishedLiveById(
            @Param("id") Long id,
            @Param("now") LocalDateTime now
    );
}
