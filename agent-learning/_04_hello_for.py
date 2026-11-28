activities = [
    {"title": "周末羽毛球", "remaining_slots": 3},
    {"title": "图书交换", "remaining_slots": 0}
]

for activity in activities:
    print(activity["title"])
    print(activity["remaining_slots"])
    print("结束")
print("for循环结束\n")


for activity in activities:
    if activity["remaining_slots"] < 0:
        print("参数错误")
    elif activity["remaining_slots"] > 0:
        print("有名额")
    else: print("已满")    