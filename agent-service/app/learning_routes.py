import asyncio
from typing import Annotated
from fastapi import APIRouter, Depends, Query
from pydantic import BaseModel, Field

from activity_filters import filter_by_district

def get_default_district() -> str:
    return "青羊区"

class ActivityPreview(BaseModel):
    title: Annotated[str, Field(min_length=1)]
    remaining_slots: Annotated[int, Field(ge=0)]

router = APIRouter()

activities = [
    {"title": "周末羽毛球", "district": "青羊区"},
    {"title": "夜间骑行", "district": "武侯区"},
    {"title": "图书交换", "district": "青羊区"},
]


@router.get("/activities")
def list_activities(district: Annotated[str, Query(min_length=1)]) -> list:
    return filter_by_district(activities, district)


@router.post("/activities/preview")
def preview_activity(activity: ActivityPreview) -> dict:
    return {
        "title": activity.title,
        "remaining_slots": activity.remaining_slots
    }

@router.get("/activities/default")
def list_default_activities(
    district: Annotated[str, Depends(get_default_district)],
) -> list:
    return filter_by_district(activities, district)

@router.get("/learning/wait")
async def wait_demo() -> dict:
    await asyncio.sleep(5)
    return {"status": "done"}
