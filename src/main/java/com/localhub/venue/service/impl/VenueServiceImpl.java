package com.localhub.venue.service.impl;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.localhub.common.exception.BusinessException;
import com.localhub.common.exception.ErrorCode;
import com.localhub.common.text.TextNormalizer;
import com.localhub.venue.domain.Venue;
import com.localhub.venue.domain.VenueStatus;
import com.localhub.venue.dto.AdminVenueResponse;
import com.localhub.venue.dto.CreateVenueRequest;
import com.localhub.venue.dto.UpdateVenueRequest;
import com.localhub.venue.dto.VenueResponse;
import com.localhub.venue.mapper.VenueMapper;
import com.localhub.venue.service.VenueService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.Objects;

/**
 * 场馆业务实现
 */
@Service
public class VenueServiceImpl implements VenueService {

    private final VenueMapper venueMapper;

    public VenueServiceImpl(VenueMapper venueMapper) {
        this.venueMapper = venueMapper;
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public List<VenueResponse> listEnabledVenues() {

        // 查询启用场馆并按地区和名称排序
        List<Venue> venues = venueMapper.selectList(
                Wrappers.<Venue>lambdaQuery()
                        .eq(
                        Venue::getStatus,
                        VenueStatus.ENABLED
                )
                        .orderByAsc(
                        Venue::getCity,
                        Venue::getDistrict,
                        Venue::getName,
                        Venue::getId
                )
        );

        // 转换为公开列表响应
        return venues.stream().map(
                this::toPublicResponse
        ).toList();

    }

    /**
     * {@inheritDoc}
     */
    @Override
    public AdminVenueResponse createVenue(CreateVenueRequest request) {

        // 构造默认启用的场馆实体
        Venue venue = new Venue();

        venue.setName(request.name().trim());
        venue.setCity(request.city().trim());
        venue.setDistrict(TextNormalizer.trimToNull(request.district()));
        venue.setAddress(request.address().trim());
        venue.setDescription(TextNormalizer.trimToNull(request.description()));
        venue.setContactPhone(request.contactPhone().trim());
        venue.setStatus(VenueStatus.ENABLED);

        // 保存场馆
        int insertedRows = venueMapper.insert(venue);

        if (insertedRows != 1) {
            throw new BusinessException(
                    ErrorCode.INTERNAL_SERVER_ERROR,
                    "场馆信息保存失败"
            );
        }

        // 转换为管理端响应
        return toAdminResponse(venue);

    }

    /**
     * {@inheritDoc}
     */
    @Override
    public List<AdminVenueResponse> listVenuesForAdmin(
            String keyword,
            String city,
            VenueStatus status
    ) {
        String normalizedKeyword = TextNormalizer.trimToNull(keyword);
        String normalizedCity = TextNormalizer.trimToNull(city);

        List<Venue> venues = venueMapper.selectList(
                Wrappers.<Venue>lambdaQuery()
                        .and(
                        normalizedKeyword != null,
                        query -> query
                                        .like(
                                Venue::getName,
                                normalizedKeyword
                        )
                                        .or()
                                        .like(
                                Venue::getAddress,
                                normalizedKeyword
                        )
                )
                        .eq(
                        normalizedCity != null,
                        Venue::getCity,
                        normalizedCity
                )
                        .eq(
                        status != null,
                        Venue::getStatus,
                        status
                )
                        .orderByAsc(
                        Venue::getCity,
                        Venue::getDistrict,
                        Venue::getName,
                        Venue::getId
                )
        );

        return venues.stream()
                .map(this::toAdminResponse)
                .toList();
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public AdminVenueResponse getVenueById(Long id) {
        return toAdminResponse(requireVenue(id));
    }

    /**
     * {@inheritDoc}
     */
    @Override
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public AdminVenueResponse updateVenue(
            Long id,
            UpdateVenueRequest request
    ) {
        // 先锁场馆，再检查已提交的引用；发布和换场馆也必须先取得这把锁
        Venue venue = venueMapper.selectByIdForUpdate(id);
        if (venue == null) {
            throw new BusinessException(
                    ErrorCode.NOT_FOUND,
                    "场馆不存在"
            );
        }

        boolean locationChanged = !Objects.equals(
                venue.getName(),
                request.name().trim()
        )
                || !Objects.equals(
                        venue.getCity(),
                        request.city().trim()
                )
                || !Objects.equals(
                        venue.getDistrict(),
                        TextNormalizer.trimToNull(request.district())
                )
                || !Objects.equals(
                        venue.getAddress(),
                        request.address().trim()
                );

        if (locationChanged && venueMapper.hasPublishedReferences(id)) {
            throw new BusinessException(
                    ErrorCode.CONFLICT,
                    "场馆已被已发布活动引用，请通过活动换场馆处理地点变更"
            );
        }

        venue.setName(request.name().trim());
        venue.setCity(request.city().trim());
        venue.setDistrict(TextNormalizer.trimToNull(request.district()));
        venue.setAddress(request.address().trim());
        venue.setDescription(TextNormalizer.trimToNull(request.description()));
        venue.setContactPhone(request.contactPhone().trim());

        int updatedRows = venueMapper.updateDetails(venue);

        if (updatedRows != 1) {
            throw new BusinessException(
                    ErrorCode.INTERNAL_SERVER_ERROR,
                    "场馆信息修改失败"
            );
        }

        return toAdminResponse(venue);
    }

    /**
     * {@inheritDoc}
     */
    @Override
    public void disableVenue(Long id) {
        Venue venue = requireVenue(id);
        if (venue.getStatus() == VenueStatus.DISABLED) {
            return;
        }

        int updatedRows = venueMapper.disableById(id);
        if (updatedRows != 1) {
            throw new BusinessException(
                    ErrorCode.INTERNAL_SERVER_ERROR,
                    "场馆停用失败"
            );
        }
    }

    /**
     * 查询场馆，不存在时抛出统一业务异常
     *
     * @param id 场馆ID
     * @return 场馆实体
     */
    private Venue requireVenue(Long id) {
        Venue venue = venueMapper.selectById(id);
        if (venue == null) {
            throw new BusinessException(
                    ErrorCode.NOT_FOUND,
                    "场馆不存在"
            );
        }
        return venue;
    }

    /**
     * 将场馆实体转换成接口响应
     *
     * @param venue 场馆实体
     * @return 场馆响应
     */
    private VenueResponse toPublicResponse(Venue venue) {
        return new VenueResponse(
                venue.getId(),
                venue.getName(),
                venue.getCity(),
                venue.getDistrict(),
                venue.getAddress(),
                venue.getDescription(),
                venue.getContactPhone()
        );
    }

    /**
     * 将场馆实体转换成管理端接口响应
     *
     * @param venue 场馆实体
     * @return 管理端场馆响应
     */
    private AdminVenueResponse toAdminResponse(Venue venue) {
        return new AdminVenueResponse(
                venue.getId(),
                venue.getName(),
                venue.getCity(),
                venue.getDistrict(),
                venue.getAddress(),
                venue.getDescription(),
                venue.getContactPhone(),
                venue.getStatus()
        );
    }

}
