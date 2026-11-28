package com.localhub.venue.service.impl;

import com.localhub.common.exception.BusinessException;
import com.localhub.common.exception.ErrorCode;
import com.localhub.venue.domain.Venue;
import com.localhub.venue.domain.VenueStatus;
import com.localhub.venue.dto.CreateVenueRequest;
import com.localhub.venue.dto.UpdateVenueRequest;
import com.localhub.venue.dto.AdminVenueResponse;
import com.localhub.venue.mapper.VenueMapper;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@DisplayName("场馆业务")
class VenueServiceImplTest {

    @Mock
    private VenueMapper venueMapper;

    @InjectMocks
    private VenueServiceImpl venueService;

    @Test
    @DisplayName("创建场馆时清理文本并返回数据库生成的ID")
    void createVenue_shouldNormalizeAndReturnResponse_whenInsertSucceeds() {
        CreateVenueRequest request = new CreateVenueRequest(
                "  城市音乐厅  ",
                "  上海市  ",
                "   ",
                "  人民大道100号  ",
                "  综合演出场馆  ",
                "  021-12345678  "
        );
        when(venueMapper.insert(any(Venue.class))).thenAnswer(invocation -> {
            Venue venue = invocation.getArgument(0);
            venue.setId(8L);
            return 1;
        });

        AdminVenueResponse response = venueService.createVenue(request);

        ArgumentCaptor<Venue> captor = ArgumentCaptor.forClass(Venue.class);
        verify(venueMapper).insert(captor.capture());
        Venue insertedVenue = captor.getValue();
        assertAll(
                () -> assertEquals("城市音乐厅", insertedVenue.getName()),
                () -> assertEquals("上海市", insertedVenue.getCity()),
                () -> assertNull(insertedVenue.getDistrict()),
                () -> assertEquals("人民大道100号", insertedVenue.getAddress()),
                () -> assertEquals("综合演出场馆", insertedVenue.getDescription()),
                () -> assertEquals("021-12345678", insertedVenue.getContactPhone()),
                () -> assertEquals(VenueStatus.ENABLED, insertedVenue.getStatus()),
                () -> assertEquals(8L, response.id())
        );
    }

    @Test
    @DisplayName("查询不存在的场馆时抛出404业务异常")
    void getVenueById_shouldThrowNotFound_whenVenueDoesNotExist() {
        when(venueMapper.selectById(99L)).thenReturn(null);

        BusinessException exception = assertThrows(
                BusinessException.class,
                () -> venueService.getVenueById(99L)
        );

        assertAll(
                () -> assertEquals(ErrorCode.NOT_FOUND, exception.getErrorCode()),
                () -> assertEquals("场馆不存在", exception.getMessage())
        );
    }

    @Test
    @DisplayName("管理端列表包含停用场馆及其状态")
    void listVenuesForAdmin_shouldIncludeStatus() {
        when(venueMapper.selectList(any())).thenReturn(List.of(
                venue(7L, VenueStatus.DISABLED)
        ));

        List<AdminVenueResponse> responses = venueService.listVenuesForAdmin(
                "旧",
                "上海市",
                VenueStatus.DISABLED
        );

        assertAll(
                () -> assertEquals(1, responses.size()),
                () -> assertEquals(7L, responses.getFirst().id()),
                () -> assertEquals(VenueStatus.DISABLED, responses.getFirst().status())
        );
    }

    @Test
    @DisplayName("修改场馆时清理文本并返回修改结果")
    void updateVenue_shouldNormalizeAndReturnResponse_whenVenueExists() {
        Venue existingVenue = venue(2L, VenueStatus.ENABLED);
        UpdateVenueRequest request = new UpdateVenueRequest(
                "  新城市剧院  ",
                "  杭州市  ",
                "  西湖区  ",
                "  曙光路20号  ",
                "   ",
                "  0571-12345678  "
        );
        when(venueMapper.selectByIdForUpdate(2L)).thenReturn(existingVenue);
        when(venueMapper.updateDetails(any(Venue.class))).thenReturn(1);

        AdminVenueResponse response = venueService.updateVenue(2L, request);

        ArgumentCaptor<Venue> captor = ArgumentCaptor.forClass(Venue.class);
        verify(venueMapper).updateDetails(captor.capture());
        Venue updatedVenue = captor.getValue();
        assertAll(
                () -> assertEquals("新城市剧院", updatedVenue.getName()),
                () -> assertEquals("杭州市", updatedVenue.getCity()),
                () -> assertEquals("西湖区", updatedVenue.getDistrict()),
                () -> assertEquals("曙光路20号", updatedVenue.getAddress()),
                () -> assertNull(updatedVenue.getDescription()),
                () -> assertEquals("0571-12345678", updatedVenue.getContactPhone()),
                () -> assertEquals("新城市剧院", response.name()),
                () -> assertNull(response.description())
        );
    }

    @Test
    @DisplayName("修改未被已发布活动引用的场馆时可以清空区县和介绍")
    void updateVenue_shouldClearDistrictAndDescription_whenVenueHasNoPublishedReferences() {
        when(venueMapper.selectByIdForUpdate(2L)).thenReturn(venue(2L, VenueStatus.ENABLED));
        when(venueMapper.updateDetails(any(Venue.class))).thenReturn(1);

        AdminVenueResponse response = venueService.updateVenue(2L, new UpdateVenueRequest(
                "旧场馆", "上海市", null, "旧地址1号", null, "021-00000000"
        ));

        ArgumentCaptor<Venue> captor = ArgumentCaptor.forClass(Venue.class);
        verify(venueMapper).hasPublishedReferences(2L);
        verify(venueMapper).updateDetails(captor.capture());
        assertAll(
                () -> assertNull(captor.getValue().getDistrict()),
                () -> assertNull(captor.getValue().getDescription()),
                () -> assertNull(response.district()),
                () -> assertNull(response.description())
        );
    }

    @Test
    @DisplayName("停用启用中的场馆时调用停用更新")
    void disableVenue_shouldUpdateStatus_whenVenueIsEnabled() {
        when(venueMapper.selectById(2L)).thenReturn(venue(2L, VenueStatus.ENABLED));
        when(venueMapper.disableById(2L)).thenReturn(1);

        venueService.disableVenue(2L);

        verify(venueMapper).disableById(2L);
    }

    @Test
    @DisplayName("重复停用场馆时直接成功且不重复更新")
    void disableVenue_shouldDoNothing_whenVenueIsAlreadyDisabled() {
        when(venueMapper.selectById(2L)).thenReturn(venue(2L, VenueStatus.DISABLED));

        venueService.disableVenue(2L);

        verify(venueMapper, never()).disableById(2L);
    }

    private Venue venue(Long id, VenueStatus status) {
        Venue venue = new Venue();
        venue.setId(id);
        venue.setName("旧场馆");
        venue.setCity("上海市");
        venue.setDistrict("黄浦区");
        venue.setAddress("旧地址1号");
        venue.setDescription("旧介绍");
        venue.setContactPhone("021-00000000");
        venue.setStatus(status);
        return venue;
    }
}
