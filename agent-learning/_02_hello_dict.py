activity = {
    "title": "周末羽毛球",
    "remaining_slots": 0
}

print(activity["title"])
print(activity["remaining_slots"])

if activity["remaining_slots"] < 0:
    print("参数错误")
elif activity["remaining_slots"] > 0:
    print("有名额")
else:
    print("已满")