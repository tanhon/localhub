def get_slot_status(remaining_slots: int) -> str:
    if remaining_slots < 0:
        return "参数错误"
    elif remaining_slots > 0:
        return "有名额"
    else: return "已满"

activities = [
    {"title": "周末羽毛球", "remaining_slots": 3},
    {"title": "图书交换", "remaining_slots": 0}
]

for activity in activities:
    status = get_slot_status(activity["remaining_slots"])
    print(activity["title"],status)

    