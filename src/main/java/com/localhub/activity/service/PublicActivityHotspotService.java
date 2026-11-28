package com.localhub.activity.service;

import java.util.List;

/** 各实例共享的公开活动热点名单。 */
public interface PublicActivityHotspotService {
    List<Long> activityIds();

    List<Long> replaceActivityIds(List<Long> ids);
}
