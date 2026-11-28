package com.localhub.venue.controller;

import com.localhub.auth.support.JwtMvcTestSupport;

import com.localhub.venue.dto.CreateVenueRequest;
import com.localhub.venue.dto.AdminVenueResponse;
import com.localhub.venue.dto.UpdateVenueRequest;
import com.localhub.venue.domain.VenueStatus;
import com.localhub.venue.service.VenueService;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 使用真实ADMIN令牌验证原有参数绑定和业务响应 */
@WebMvcTest(AdminVenueController.class)
@DisplayName("管理端场馆接口")
class AdminVenueControllerTest extends JwtMvcTestSupport {

    @Override
    protected List<String> jwtRoles() {
        return List.of("ADMIN");
    }


    @MockitoBean
    private VenueService venueService;

    @Test
    @DisplayName("合法请求创建场馆时返回统一成功响应")
    void createVenue_shouldReturnSuccess_whenRequestIsValid() throws Exception {
        when(venueService.createVenue(any(CreateVenueRequest.class)))
                .thenReturn(response("城市音乐厅"));

        mockMvc.perform(authenticatedPost("/api/admin/venues")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(validRequestJson("城市音乐厅")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.id").value(8))
                .andExpect(jsonPath("$.data.name").value("城市音乐厅"));
    }

    @Test
    @DisplayName("管理端可以按关键字、城市和状态查询场馆")
    void listVenues_shouldReturnMatchingVenues() throws Exception {
        when(venueService.listVenuesForAdmin(
                "音乐",
                "上海市",
                VenueStatus.ENABLED
        )).thenReturn(List.of(response("城市音乐厅")));

        mockMvc.perform(authenticatedGet("/api/admin/venues")
                        .param("keyword", "音乐")
                        .param("city", "上海市")
                        .param("status", "ENABLED"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].id").value(8))
                .andExpect(jsonPath("$.data[0].name").value("城市音乐厅"))
                .andExpect(jsonPath("$.data[0].status").value("ENABLED"));
    }

    @Test
    @DisplayName("根据ID查询场馆时返回统一成功响应")
    void getVenue_shouldReturnSuccess_whenVenueExists() throws Exception {
        when(venueService.getVenueById(8L)).thenReturn(response("城市音乐厅"));

        mockMvc.perform(authenticatedGet("/api/admin/venues/8"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.id").value(8))
                .andExpect(jsonPath("$.data.city").value("上海市"));

        verify(venueService).getVenueById(8L);
    }

    @Test
    @DisplayName("合法请求修改场馆时返回修改后的数据")
    void updateVenue_shouldReturnSuccess_whenRequestIsValid() throws Exception {
        when(venueService.updateVenue(eq(8L), any(UpdateVenueRequest.class)))
                .thenReturn(response("新城市音乐厅"));

        mockMvc.perform(authenticatedPut("/api/admin/venues/8")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(validRequestJson("新城市音乐厅")))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.id").value(8))
                .andExpect(jsonPath("$.data.name").value("新城市音乐厅"));
    }

    @Test
    @DisplayName("停用场馆时返回不携带数据的成功响应")
    void disableVenue_shouldReturnSuccess() throws Exception {
        mockMvc.perform(authenticatedDelete("/api/admin/venues/8"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.message").value("success"))
                .andExpect(jsonPath("$.data").doesNotExist());

        verify(venueService).disableVenue(8L);
    }

    private AdminVenueResponse response(String name) {
        return new AdminVenueResponse(
                8L,
                name,
                "上海市",
                "黄浦区",
                "人民大道100号",
                "综合演出场馆",
                "021-12345678",
                VenueStatus.ENABLED
        );
    }

    private String validRequestJson(String name) {
        return """
                {
                  "name": "%s",
                  "city": "上海市",
                  "district": "黄浦区",
                  "address": "人民大道100号",
                  "description": "综合演出场馆",
                  "contactPhone": "021-12345678"
                }
                """.formatted(name);
    }
}
