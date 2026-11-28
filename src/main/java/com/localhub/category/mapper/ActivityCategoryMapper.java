package com.localhub.category.mapper;

import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import com.localhub.category.domain.ActivityCategory;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Update;

/**
 * 活动分类的数据访问接口
 */
@Mapper
public interface ActivityCategoryMapper extends BaseMapper<ActivityCategory> {

    /** 更新分类资料和公开详情所用的资料版本，允许清空图标。 */
    @Update("""
            UPDATE activity_category
            SET name = #{category.name},
                icon_url = #{category.iconUrl,jdbcType=VARCHAR},
                sort_order = #{category.sortOrder},
                updated_at = GREATEST(CURRENT_TIMESTAMP(3), TIMESTAMPADD(MICROSECOND, 1000, updated_at))
            WHERE id = #{category.id}
            """)
    int updateDetails(@Param("category") ActivityCategory category);

    /** 停用分类并推进资料版本。 */
    @Update("""
            UPDATE activity_category
            SET status = 'DISABLED',
                updated_at = GREATEST(CURRENT_TIMESTAMP(3), TIMESTAMPADD(MICROSECOND, 1000, updated_at))
            WHERE id = #{id}
            """)
    int disableById(@Param("id") Long id);
}
