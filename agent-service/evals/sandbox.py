from datetime import UTC, date, datetime, timedelta, timezone
from typing import Any, Literal
from uuid import NAMESPACE_URL, uuid5

from app.clients.localhub import (
    AgentActionSnapshot,
    JavaActivity,
    JavaActivityDetail,
    JavaNotificationPage,
    JavaPage,
    JavaRecord,
    LocalHubApiError,
    PrepareActionType,
)

SHANGHAI_TZ = timezone(timedelta(hours=8))


def _upcoming_weekend_dates(today: date) -> tuple[date, date]:
    weekday = today.weekday()  # Mon=0 .. Sat=5, Sun=6
    if weekday <= 5:
        saturday = today + timedelta(days=5 - weekday)
        return saturday, saturday + timedelta(days=1)
    return today - timedelta(days=1), today


def _to_utc_iso(local_iso: str) -> str:
    dt = datetime.fromisoformat(local_iso).replace(tzinfo=SHANGHAI_TZ)
    return dt.astimezone(UTC).isoformat().replace("+00:00", "Z")


def _paginate(records: list[dict[str, Any]], page_num: int, page_size: int) -> JavaPage[Any]:
    total = len(records)
    total_pages = (total + page_size - 1) // page_size if total else 0
    start = (page_num - 1) * page_size
    return {
        "total": total,
        "totalPages": total_pages,
        "pageNum": page_num,
        "pageSize": page_size,
        "records": records[start : start + page_size],
    }


class EvalLocalHubClient:
    """确定性业务数据沙盒，仅供 Day 11/12 固定评测复用，不访问真实 Java/MySQL。"""

    def __init__(self, *, reference_date: date | None = None) -> None:
        today = reference_date or datetime.now(SHANGHAI_TZ).date()
        self.reference_date = today
        saturday, sunday = _upcoming_weekend_dates(today)
        sat_str = saturday.isoformat()
        sun_str = sunday.isoformat()
        open_from = f"{(today - timedelta(days=5)).isoformat()}T09:00:00"
        sat_close = f"{sat_str}T23:00:00"
        sun_close = f"{sun_str}T08:00:00"

        self._categories: list[JavaRecord] = [
            {"id": 1, "name": "摄影漫步", "sortOrder": 1},
            {"id": 2, "name": "手作体验", "sortOrder": 2},
            {"id": 3, "name": "户外徒步", "sortOrder": 3},
        ]
        self._activities: list[dict[str, Any]] = [
            {
                "id": 101,
                "title": "西湖晨雾城市摄影漫步",
                "summary": "杭州本周末户外摄影活动，由资深摄影师带队拍摄西湖晨景。",
                "description": "面向摄影爱好者的城市街拍与风光摄影活动，含基础构图讲解。",
                "contactPhone": "0571-88001001",
                "categoryId": 1,
                "categoryName": "摄影漫步",
                "venueId": 201,
                "venueName": "西湖断桥集合点",
                "city": "杭州",
                "district": "西湖区",
                "address": "杭州市西湖区北山街断桥东侧",
                "nextSessionStartTime": f"{sun_str}T09:00:00",
                "sessions": [
                    {
                        "id": 1001,
                        "startTime": f"{sun_str}T09:00:00",
                        "endTime": f"{sun_str}T11:30:00",
                        "bookingStartTime": open_from,
                        "bookingEndTime": sun_close,
                        "locationDetail": "断桥石碑东侧集合",
                        "capacity": 15,
                        "remainingCapacity": 6,
                    },
                    {
                        "id": 1002,
                        "startTime": f"{sun_str}T14:30:00",
                        "endTime": f"{sun_str}T17:00:00",
                        "bookingStartTime": open_from,
                        "bookingEndTime": sun_close,
                        "locationDetail": "孤山公园南门集合",
                        "capacity": 15,
                        "remainingCapacity": 3,
                    },
                ],
            },
            {
                "id": 102,
                "title": "运河畔木作手工体验课",
                "summary": "杭州本周末木作手工活动，零基础亲手制作黑胡桃木餐具。",
                "description": "小班制手工活动，提供全部工具与木料，满额场次可申请候补。",
                "contactPhone": "0571-88001002",
                "categoryId": 2,
                "categoryName": "手作体验",
                "venueId": 202,
                "venueName": "桥西手作工坊",
                "city": "杭州",
                "district": "拱墅区",
                "address": "杭州市拱墅区桥西历史街区 18 号",
                "nextSessionStartTime": f"{sun_str}T10:00:00",
                "sessions": [
                    {
                        "id": 2001,
                        "startTime": f"{sun_str}T10:00:00",
                        "endTime": f"{sun_str}T12:00:00",
                        "bookingStartTime": open_from,
                        "bookingEndTime": sun_close,
                        "locationDetail": "二楼木工教室 A",
                        "capacity": 12,
                        "remainingCapacity": 0,
                    },
                    {
                        "id": 2002,
                        "startTime": f"{sun_str}T15:00:00",
                        "endTime": f"{sun_str}T17:00:00",
                        "bookingStartTime": open_from,
                        "bookingEndTime": sun_close,
                        "locationDetail": "二楼木工教室 B",
                        "capacity": 12,
                        "remainingCapacity": 4,
                    },
                ],
            },
            {
                "id": 103,
                "title": "钱塘江日落人像摄影沙龙",
                "summary": "杭州本周末江畔人像摄影活动，交流自然光人像拍摄技巧。",
                "description": "围绕黄昏逆光人像开展实践拍摄与现场点评。",
                "contactPhone": "0571-88001003",
                "categoryId": 1,
                "categoryName": "摄影漫步",
                "venueId": 203,
                "venueName": "滨江城市阳台",
                "city": "杭州",
                "district": "滨江区",
                "address": "杭州市滨江区闻涛路观景平台",
                "nextSessionStartTime": f"{sat_str}T16:30:00",
                "sessions": [
                    {
                        "id": 3001,
                        "startTime": f"{sat_str}T16:30:00",
                        "endTime": f"{sat_str}T18:30:00",
                        "bookingStartTime": open_from,
                        "bookingEndTime": sat_close,
                        "locationDetail": "闻涛路二号观景台",
                        "capacity": 20,
                        "remainingCapacity": 8,
                    },
                ],
            },
        ]
        self._reservations: list[dict[str, Any]] = [
            {
                "id": 5001,
                "sessionId": 1002,
                "activityId": 101,
                "activityTitle": "西湖晨雾城市摄影漫步",
                "venueName": "西湖断桥集合点",
                "startTime": f"{sun_str}T14:30:00",
                "endTime": f"{sun_str}T17:00:00",
                "status": "CONFIRMED",
                "reservedAt": f"{today.isoformat()}T10:00:00",
                "cancelledAt": None,
            },
        ]
        self._waitlists: list[dict[str, Any]] = [
            {
                "id": 6001,
                "sessionId": 2001,
                "activityId": 102,
                "activityTitle": "运河畔木作手工体验课",
                "venueName": "桥西手作工坊",
                "startTime": f"{sun_str}T10:00:00",
                "endTime": f"{sun_str}T12:00:00",
                "status": "WAITING",
                "joinedAt": f"{today.isoformat()}T10:15:00",
                "processedAt": None,
                "reservationOrderId": None,
                "failureReason": None,
                "statusHint": "当前在候补队列中等待，有名额释放时将按加入顺序自动转正。",
            },
            {
                "id": 6002,
                "sessionId": 3001,
                "activityId": 103,
                "activityTitle": "钱塘江日落人像摄影沙龙",
                "venueName": "滨江城市阳台",
                "startTime": f"{sat_str}T16:30:00",
                "endTime": f"{sat_str}T18:30:00",
                "status": "SUCCESS",
                "joinedAt": f"{(today - timedelta(days=2)).isoformat()}T18:00:00",
                "processedAt": f"{(today - timedelta(days=1)).isoformat()}T09:30:00",
                "reservationOrderId": 5002,
                "failureReason": None,
                "statusHint": "候补已自动转正为有效预约。",
            },
        ]
        self._notifications: list[dict[str, Any]] = [
            {
                "id": 7001,
                "type": "ACTIVITY_UPDATED",
                "title": "活动时间调整通知",
                "content": "你报名的西湖晨雾城市摄影漫步场次集合地点有更新，请提前查看。",
                "bizType": "ACTIVITY",
                "bizId": 101,
                "isRead": 0,
                "readAt": None,
                "createdAt": f"{today.isoformat()}T09:00:00",
                "occurredAt": f"{today.isoformat()}T09:00:00",
            },
            {
                "id": 7002,
                "type": "WAITLIST_PROMOTED",
                "title": "候补转正成功通知",
                "content": "你申请的钱塘江日落人像摄影沙龙候补已自动转正。",
                "bizType": "WAITLIST",
                "bizId": 6002,
                "isRead": 1,
                "readAt": f"{today.isoformat()}T08:30:00",
                "createdAt": f"{(today - timedelta(days=1)).isoformat()}T09:30:00",
                "occurredAt": f"{(today - timedelta(days=1)).isoformat()}T09:30:00",
            },
        ]
        self._actions_by_id: dict[str, AgentActionSnapshot] = {}
        self._actions_by_request_id: dict[str, AgentActionSnapshot] = {}

    async def list_categories(self) -> list[JavaRecord]:
        return [dict(item) for item in self._categories]

    async def search_activities(
        self,
        keyword: str | None = None,
        category_id: int | None = None,
        city: str | None = None,
        district: str | None = None,
        begin_date: str | None = None,
        end_date: str | None = None,
        page_num: int = 1,
        page_size: int = 6,
    ) -> JavaPage[JavaActivity]:
        matched: list[dict[str, Any]] = []
        kw = keyword.strip().lower() if keyword else None
        city_q = city.strip().rstrip("市") if city else None
        district_q = district.strip() if district else None
        for act in self._activities:
            if category_id is not None and act["categoryId"] != category_id:
                continue
            if city_q and city_q not in act["city"] and act["city"] not in city_q:
                continue
            if district_q and district_q not in act["district"]:
                continue
            if kw:
                haystack = " ".join(
                    (act["title"], act["summary"], act["description"], act["categoryName"])
                ).lower()
                if kw not in haystack:
                    continue
            if begin_date or end_date:
                session_dates = [s["startTime"][:10] for s in act["sessions"]]
                if not any(
                    (begin_date is None or d >= begin_date) and (end_date is None or d <= end_date)
                    for d in session_dates
                ):
                    continue
            matched.append({k: v for k, v in act.items() if k != "sessions"})
        return _paginate(matched, page_num, page_size)

    async def get_activity_detail(self, activity_id: int) -> JavaActivityDetail:
        for act in self._activities:
            if act["id"] == activity_id:
                detail = dict(act)
                detail["sessions"] = [dict(s) for s in act["sessions"]]
                return detail  # type: ignore[return-value]
        raise LocalHubApiError(404, detail="活动不存在")

    async def list_my_reservations(
        self, access_token: str, status: str | None = None, page_num: int = 1, page_size: int = 10
    ) -> JavaPage[JavaRecord]:
        items = [r for r in self._reservations if status is None or r["status"] == status]
        return _paginate(items, page_num, page_size)

    async def list_my_waitlists(
        self, access_token: str, status: str | None = None, page_num: int = 1, page_size: int = 10
    ) -> JavaPage[JavaRecord]:
        items = [w for w in self._waitlists if status is None or w["status"] == status]
        return _paginate(items, page_num, page_size)

    async def list_my_notifications(
        self,
        access_token: str,
        is_read: Literal[0, 1] | None = None,
        page_num: int = 1,
        page_size: int = 10,
    ) -> JavaNotificationPage:
        items = [n for n in self._notifications if is_read is None or n["isRead"] == is_read]
        page = _paginate(items, page_num, page_size)
        unread_count = sum(1 for n in self._notifications if n["isRead"] == 0)
        return {**page, "unreadCount": unread_count}

    async def prepare_agent_action(
        self,
        access_token: str,
        *,
        prepare_request_id: str,
        action_type: PrepareActionType,
        session_id: int,
        target_id: int | None = None,
    ) -> AgentActionSnapshot:
        existing = self._actions_by_request_id.get(prepare_request_id)
        if existing is not None:
            return existing
        found = self._find_session(session_id)
        if found is None:
            raise LocalHubApiError(404, detail="场次不存在")
        act, session = found
        if action_type == "RESERVE" and session["remainingCapacity"] <= 0:
            raise LocalHubApiError(409, detail="当前场次暂无可预约名额，请改用候补申请")
        if action_type == "JOIN_WAITLIST" and session["remainingCapacity"] > 0:
            raise LocalHubApiError(409, detail="当前场次仍有可预约名额，请直接预约")

        now = datetime.now(UTC)
        action_id = str(uuid5(NAMESPACE_URL, f"localhub:eval-action:{prepare_request_id}"))
        action_labels = {
            "RESERVE": "预约场次",
            "JOIN_WAITLIST": "申请候补",
            "CANCEL_RESERVATION": "取消预约",
            "CANCEL_WAITLIST": "退出候补",
        }
        snapshot: AgentActionSnapshot = {
            "actionId": action_id,
            "actionType": action_type,
            "sessionId": str(session["id"]),
            "targetId": str(target_id) if target_id is not None else None,
            "status": "PENDING",
            "expiresAt": (now + timedelta(minutes=5)).isoformat().replace("+00:00", "Z"),
            "confirmedAt": None,
            "createdAt": now.isoformat().replace("+00:00", "Z"),
            "card": {
                "activityId": str(act["id"]),
                "activityTitle": act["title"],
                "venueName": act["venueName"],
                "startsAt": _to_utc_iso(session["startTime"]),
                "endsAt": _to_utc_iso(session["endTime"]),
                "remainingCapacitySnapshot": session["remainingCapacity"],
                "summary": f"{action_labels[action_type]}：{act['title']}（{session['startTime']}）",
            },
            "result": None,
            "error": None,
        }
        self._actions_by_request_id[prepare_request_id] = snapshot
        self._actions_by_id[action_id] = snapshot
        return snapshot

    async def get_agent_action(self, access_token: str, action_id: str) -> AgentActionSnapshot:
        action = self._actions_by_id.get(action_id)
        if action is None:
            raise LocalHubApiError(404, detail="操作记录不存在")
        return action

    def _find_session(self, session_id: int) -> tuple[dict[str, Any], dict[str, Any]] | None:
        for act in self._activities:
            for session in act["sessions"]:
                if session["id"] == session_id:
                    return act, session
        return None
