package com.localhub.category.service.impl;

import com.localhub.category.service.PublicCategoryCache;
import com.localhub.category.domain.ActivityCategory;
import com.localhub.category.domain.ActivityCategoryStatus;
import com.localhub.category.dto.AdminActivityCategoryResponse;
import com.localhub.category.dto.CreateActivityCategoryRequest;
import com.localhub.category.dto.UpdateActivityCategoryRequest;
import com.localhub.category.mapper.ActivityCategoryMapper;
import com.localhub.common.exception.BusinessException;
import com.localhub.common.exception.ErrorCode;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("活动分类业务")
class ActivityCategoryServiceImplTest {

    @Mock
    private ActivityCategoryMapper activityCategoryMapper;
    @Mock
    private PublicCategoryCache publicCategoryCache;

    @InjectMocks
    private ActivityCategoryServiceImpl activityCategoryService;

    @Test
    @DisplayName("分类名称已存在时拒绝插入")
    void createCategory_shouldThrowConflictAndNotInsert_whenNameAlreadyExists() {
        // Arrange：准备请求，并规定模拟 Mapper 的查询结果
        CreateActivityCategoryRequest request = new CreateActivityCategoryRequest(
                "音乐",
                "/icons/music.svg",
                10
        );
        when(activityCategoryMapper.exists(any())).thenReturn(true);

        // Act：执行待测试方法，并接住预期的业务异常
        BusinessException exception = assertThrows(
                BusinessException.class,
                () -> activityCategoryService.createCategory(request)
        );

        // Assert：检查异常内容，并确认重复分类没有进入插入流程
        assertAll(
                () -> assertEquals(ErrorCode.CONFLICT, exception.getErrorCode()),
                () -> assertEquals("活动分类名称已存在", exception.getMessage())
        );
        verify(activityCategoryMapper, never()).insert(any(ActivityCategory.class));
    }

    @Test
    @DisplayName("分类名称不存在时允许插入")
    void createCategory_shouldInsertAndReturnResponse_whenNameIsAvailable(){
        // Arrange：准备请求，并规定模拟 Mapper 的查询结果
        CreateActivityCategoryRequest request =
                new CreateActivityCategoryRequest(
                        "  运动健身  ",
                        "  /icons/sports.svg  ",
                        90
                );

        when(activityCategoryMapper.exists(any())).thenReturn(false);

        when(activityCategoryMapper.insert(any(ActivityCategory.class)))
                .thenAnswer(invocation -> {
                    ActivityCategory category = invocation.getArgument(0);

                    // 模拟数据库生成自增 ID 并回填
                    category.setId(9L);

                    // 模拟 INSERT 影响一行
                    return 1;
                });

        // Act：执行待测试方法并获取响应结果
        AdminActivityCategoryResponse response = activityCategoryService.createCategory(request);

        ArgumentCaptor<ActivityCategory> captor =
                ArgumentCaptor.forClass(ActivityCategory.class);

        verify(activityCategoryMapper).insert(captor.capture()); // 捕获传给mapper的实体

        ActivityCategory insertedCategory = captor.getValue();

        // Assert：检查写入数据库的实体和返回结果
        assertNotNull(insertedCategory);
        assertNotNull(response);

        assertAll(
                "检查新增分类的数据",

                // 检查传给 Mapper 的实体
                () -> assertEquals(
                        "运动健身",
                        insertedCategory.getName(),
                        "保存的分类名称不正确"
                ),
                () -> assertEquals(
                        "/icons/sports.svg",
                        insertedCategory.getIconUrl(),
                        "保存的图标地址不正确"
                ),
                () -> assertEquals(
                        90,
                        insertedCategory.getSortOrder(),
                        "保存的排序值不正确"
                ),
                () -> assertEquals(
                        ActivityCategoryStatus.ENABLED,
                        insertedCategory.getStatus(),
                        "保存的分类状态不正确"
                ),

                // 检查 Service 返回给 Controller 的结果
                () -> assertEquals(
                        9L,
                        response.id(),
                        "返回的分类 ID 不正确"
                ),
                () -> assertEquals(
                        "运动健身",
                        response.name(),
                        "返回的分类名称不正确"
                ),
                () -> assertEquals(
                        "/icons/sports.svg",
                        response.iconUrl(),
                        "返回的图标地址不正确"
                ),
                () -> assertEquals(
                        90,
                        response.sortOrder(),
                        "返回的排序值不正确"
                ),
                () -> assertEquals(
                        ActivityCategoryStatus.ENABLED,
                        response.status(),
                        "返回的分类状态不正确"
                )
        );

    }

    @Test
    @DisplayName("插入分类失败时抛出服务器异常")
    void createCategory_shouldThrowInternalServerError_whenInsertAffectsNoRows() {
        // Arrange：准备一个名称不存在的新分类
        CreateActivityCategoryRequest request =
                new CreateActivityCategoryRequest(
                        "运动健身",
                        "/icons/sports.svg",
                        90
                );

        // 模拟数据库中没有重复名称
        when(activityCategoryMapper.exists(any()))
                .thenReturn(false);

        // 模拟 INSERT 没有成功写入任何一行
        when(activityCategoryMapper.insert(any(ActivityCategory.class)))
                .thenReturn(0);

        // Act：执行方法并接住业务异常
        BusinessException exception = assertThrows(
                BusinessException.class,
                () -> activityCategoryService.createCategory(request)
        );

        // Assert：检查异常的错误码和提示
        assertAll(
                () -> assertEquals(
                        ErrorCode.INTERNAL_SERVER_ERROR,
                        exception.getErrorCode()
                ),
                () -> assertEquals(
                        "活动分类保存失败",
                        exception.getMessage()
                )
        );

        // 确认程序确实执行了 INSERT
        verify(activityCategoryMapper)
                .insert(any(ActivityCategory.class));
    }

    @Test
    @DisplayName("查询不存在的分类时抛出404业务异常")
    void getCategoryById_shouldThrowNotFound_whenCategoryDoesNotExist() {
        when(activityCategoryMapper.selectById(99L)).thenReturn(null);

        BusinessException exception = assertThrows(
                BusinessException.class,
                () -> activityCategoryService.getCategoryById(99L)
        );

        assertAll(
                () -> assertEquals(ErrorCode.NOT_FOUND, exception.getErrorCode()),
                () -> assertEquals("活动分类不存在", exception.getMessage())
        );
    }

    @Test
    @DisplayName("管理端列表包含停用分类及其状态")
    void listCategoriesForAdmin_shouldIncludeStatus() {
        when(activityCategoryMapper.selectList(any())).thenReturn(List.of(
                category(3L, "旧分类", null, 30, ActivityCategoryStatus.DISABLED)
        ));

        List<AdminActivityCategoryResponse> responses =
                activityCategoryService.listCategoriesForAdmin("旧", ActivityCategoryStatus.DISABLED);

        assertAll(
                () -> assertEquals(1, responses.size()),
                () -> assertEquals(3L, responses.getFirst().id()),
                () -> assertEquals(ActivityCategoryStatus.DISABLED, responses.getFirst().status())
        );
    }

    @Test
    @DisplayName("修改分类时清理文本并返回修改结果")
    void updateCategory_shouldNormalizeAndReturnResponse_whenCategoryExists() {
        ActivityCategory existingCategory = category(
                1L,
                "旧分类",
                "/icons/old.svg",
                10,
                ActivityCategoryStatus.ENABLED
        );
        UpdateActivityCategoryRequest request = new UpdateActivityCategoryRequest(
                "  新分类  ",
                "  /icons/new.svg  ",
                20
        );
        when(activityCategoryMapper.selectById(1L)).thenReturn(existingCategory);
        when(activityCategoryMapper.exists(any())).thenReturn(false);
        when(activityCategoryMapper.updateDetails(any(ActivityCategory.class))).thenReturn(1);

        AdminActivityCategoryResponse response = activityCategoryService.updateCategory(1L, request);

        ArgumentCaptor<ActivityCategory> captor = ArgumentCaptor.forClass(ActivityCategory.class);
        verify(activityCategoryMapper).updateDetails(captor.capture());
        ActivityCategory updatedCategory = captor.getValue();

        assertAll(
                () -> assertEquals("新分类", updatedCategory.getName()),
                () -> assertEquals("/icons/new.svg", updatedCategory.getIconUrl()),
                () -> assertEquals(20, updatedCategory.getSortOrder()),
                () -> assertEquals(1L, response.id()),
                () -> assertEquals("新分类", response.name())
        );
    }

    @Test
    @DisplayName("修改分类时可以清空已有图标")
    void updateCategory_shouldClearIcon_whenIconIsBlank() {
        ActivityCategory existingCategory = category(
                1L, "音乐", "/icons/music.svg", 10, ActivityCategoryStatus.ENABLED
        );
        when(activityCategoryMapper.selectById(1L)).thenReturn(existingCategory);
        when(activityCategoryMapper.updateDetails(any(ActivityCategory.class))).thenReturn(1);

        AdminActivityCategoryResponse response = activityCategoryService.updateCategory(
                1L, new UpdateActivityCategoryRequest("音乐", "   ", 10)
        );

        ArgumentCaptor<ActivityCategory> captor = ArgumentCaptor.forClass(ActivityCategory.class);
        verify(activityCategoryMapper).updateDetails(captor.capture());
        assertNull(captor.getValue().getIconUrl());
        assertNull(response.iconUrl());
    }

    @Test
    @DisplayName("修改分类为其他分类已使用的名称时返回冲突")
    void updateCategory_shouldThrowConflict_whenAnotherCategoryUsesName() {
        ActivityCategory existingCategory = category(
                1L,
                "音乐",
                "/icons/music.svg",
                10,
                ActivityCategoryStatus.ENABLED
        );
        UpdateActivityCategoryRequest request = new UpdateActivityCategoryRequest(
                "运动",
                "/icons/sports.svg",
                20
        );
        when(activityCategoryMapper.selectById(1L)).thenReturn(existingCategory);
        when(activityCategoryMapper.exists(any())).thenReturn(true);

        BusinessException exception = assertThrows(
                BusinessException.class,
                () -> activityCategoryService.updateCategory(1L, request)
        );

        assertEquals(ErrorCode.CONFLICT, exception.getErrorCode());
        verify(activityCategoryMapper, never()).updateDetails(any(ActivityCategory.class));
    }

    @Test
    @DisplayName("停用启用中的分类时调用停用更新")
    void disableCategory_shouldUpdateStatus_whenCategoryIsEnabled() {
        ActivityCategory existingCategory = category(
                1L,
                "音乐",
                "/icons/music.svg",
                10,
                ActivityCategoryStatus.ENABLED
        );
        when(activityCategoryMapper.selectById(1L)).thenReturn(existingCategory);
        when(activityCategoryMapper.disableById(1L)).thenReturn(1);

        activityCategoryService.disableCategory(1L);

        verify(activityCategoryMapper).disableById(1L);
    }

    @Test
    @DisplayName("重复停用分类时直接成功且不重复更新")
    void disableCategory_shouldDoNothing_whenCategoryIsAlreadyDisabled() {
        ActivityCategory existingCategory = category(
                1L,
                "音乐",
                "/icons/music.svg",
                10,
                ActivityCategoryStatus.DISABLED
        );
        when(activityCategoryMapper.selectById(1L)).thenReturn(existingCategory);

        activityCategoryService.disableCategory(1L);

        verify(activityCategoryMapper, never()).disableById(1L);
    }

    private ActivityCategory category(
            Long id,
            String name,
            String iconUrl,
            Integer sortOrder,
            ActivityCategoryStatus status) {
        ActivityCategory category = new ActivityCategory();
        category.setId(id);
        category.setName(name);
        category.setIconUrl(iconUrl);
        category.setSortOrder(sortOrder);
        category.setStatus(status);
        return category;
    }

}
