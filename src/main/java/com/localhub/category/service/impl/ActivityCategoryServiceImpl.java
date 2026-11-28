package com.localhub.category.service.impl;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.localhub.category.domain.ActivityCategory;
import com.localhub.category.domain.ActivityCategoryStatus;
import com.localhub.category.dto.AdminActivityCategoryResponse;
import com.localhub.category.dto.ActivityCategoryResponse;
import com.localhub.category.dto.CreateActivityCategoryRequest;
import com.localhub.category.dto.UpdateActivityCategoryRequest;
import com.localhub.category.mapper.ActivityCategoryMapper;
import com.localhub.category.service.ActivityCategoryService;
import com.localhub.category.service.PublicCategoryCache;
import com.localhub.common.exception.BusinessException;
import com.localhub.common.exception.ErrorCode;
import com.localhub.common.text.TextNormalizer;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

/**
 * 活动分类业务实现
 */
@Service
public class ActivityCategoryServiceImpl implements ActivityCategoryService {

    private final ActivityCategoryMapper activityCategoryMapper;
    private final PublicCategoryCache publicCategoryCache;

    public ActivityCategoryServiceImpl(
            ActivityCategoryMapper activityCategoryMapper,
            PublicCategoryCache publicCategoryCache
    ) {
        this.activityCategoryMapper = activityCategoryMapper;
        this.publicCategoryCache = publicCategoryCache;
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public List<ActivityCategoryResponse> listEnabledCategories() {
        return publicCategoryCache.getOrLoad(this::queryEnabledCategories);
    }

    private List<ActivityCategoryResponse> queryEnabledCategories() {
        // 查询启用分类并按展示顺序排序
        List<ActivityCategory> categories = activityCategoryMapper.selectList(
                Wrappers.<ActivityCategory>lambdaQuery()
                        .eq(ActivityCategory::getStatus, ActivityCategoryStatus.ENABLED)
                        .orderByAsc(ActivityCategory::getSortOrder, ActivityCategory::getId)
        );

        // 转换为公开列表响应
        return categories.stream()
                .map(this::toPublicResponse)
                .toList();
    }

    /**
     * {@inheritDoc}
     */
    @Override
    @Transactional
    public AdminActivityCategoryResponse createCategory(CreateActivityCategoryRequest request) {

        // 构造默认启用的分类实体
        ActivityCategory activityCategory = new ActivityCategory();
        String normalizedName = request.name().trim();

        activityCategory.setName(normalizedName);
        activityCategory.setIconUrl(TextNormalizer.trimToNull(request.iconUrl()));
        activityCategory.setSortOrder(request.sortOrder());
        activityCategory.setStatus(ActivityCategoryStatus.ENABLED);

        // 检查名称是否重复
        boolean exists = activityCategoryMapper.exists(
                Wrappers.<ActivityCategory>lambdaQuery()
                        .eq(
                                ActivityCategory::getName,
                                normalizedName
                        )
        );
        if (exists) {
            throw new BusinessException(
                    ErrorCode.CONFLICT,
                    "活动分类名称已存在"
            );
        }


        // 保存分类
        int insertedRows = activityCategoryMapper.insert(activityCategory);

        if (insertedRows != 1) {
            throw new BusinessException(
                    ErrorCode.INTERNAL_SERVER_ERROR,
                    "活动分类保存失败"
            );
        }

        publicCategoryCache.evictAfterCommit();
        return toAdminResponse(activityCategory);

    }

    /**
     * {@inheritDoc}
     */
    @Override
    public List<AdminActivityCategoryResponse> listCategoriesForAdmin(
            String keyword,
            ActivityCategoryStatus status) {
        String normalizedKeyword = TextNormalizer.trimToNull(keyword);

        List<ActivityCategory> categories = activityCategoryMapper.selectList(
                Wrappers.<ActivityCategory>lambdaQuery()
                        .like(normalizedKeyword != null, ActivityCategory::getName, normalizedKeyword)
                        .eq(status != null, ActivityCategory::getStatus, status)
                        .orderByAsc(ActivityCategory::getSortOrder, ActivityCategory::getId)
        );

        return categories.stream()
                .map(this::toAdminResponse)
                .toList();
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public AdminActivityCategoryResponse getCategoryById(Long id) {
        return toAdminResponse(requireCategory(id));
    }

    /**
     * {@inheritDoc}
     */
    @Override
    @Transactional
    public AdminActivityCategoryResponse updateCategory(
            Long id,
            UpdateActivityCategoryRequest request) {
        ActivityCategory category = requireCategory(id);
        String normalizedName = request.name().trim();

        boolean nameExists = activityCategoryMapper.exists(
                Wrappers.<ActivityCategory>lambdaQuery()
                        .eq(ActivityCategory::getName, normalizedName)
                        .ne(ActivityCategory::getId, id)
        );
        if (nameExists) {
            throw new BusinessException(
                    ErrorCode.CONFLICT,
                    "活动分类名称已存在"
            );
        }

        category.setName(normalizedName);
        category.setIconUrl(TextNormalizer.trimToNull(request.iconUrl()));
        category.setSortOrder(request.sortOrder());

        int updatedRows = activityCategoryMapper.updateDetails(category);
        if (updatedRows != 1) {
            throw new BusinessException(
                    ErrorCode.INTERNAL_SERVER_ERROR,
                    "活动分类修改失败"
            );
        }
        publicCategoryCache.evictAfterCommit();
        return toAdminResponse(category);

    }

    /**
     * {@inheritDoc}
     */
    @Override
    @Transactional
    public void disableCategory(Long id) {
        ActivityCategory category = requireCategory(id);
        if (category.getStatus() == ActivityCategoryStatus.DISABLED) {
            return;
        }

        int updatedRows = activityCategoryMapper.disableById(id);
        if (updatedRows != 1) {
            throw new BusinessException(
                    ErrorCode.INTERNAL_SERVER_ERROR,
                    "活动分类停用失败"
            );
        }
        publicCategoryCache.evictAfterCommit();
    }

    /**
     * 查询分类，不存在时抛出统一业务异常
     *
     * @param id 分类ID
     * @return 分类实体
     */
    private ActivityCategory requireCategory(Long id) {
        ActivityCategory category = activityCategoryMapper.selectById(id);
        if (category == null) {
            throw new BusinessException(
                    ErrorCode.NOT_FOUND,
                    "活动分类不存在"
            );
        }
        return category;
    }

    /**
     * 将分类实体转换为公开接口响应
     *
     * @param category 分类实体
     * @return 公开分类响应
     */
    private ActivityCategoryResponse toPublicResponse(ActivityCategory category) {
        return new ActivityCategoryResponse(
                category.getId(),
                category.getName(),
                category.getIconUrl(),
                category.getSortOrder()
        );

    }

    /**
     * 将分类实体转换为管理端响应
     *
     * @param category 分类实体
     * @return 管理端分类响应
     */
    private AdminActivityCategoryResponse toAdminResponse(ActivityCategory category) {
        return new AdminActivityCategoryResponse(
                category.getId(),
                category.getName(),
                category.getIconUrl(),
                category.getSortOrder(),
                category.getStatus()
        );
    }
}
