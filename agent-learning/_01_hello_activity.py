activity_name = "周末羽毛球"
remaining_slots = -1

print("图书交换",activity_name)
print("剩余名额", remaining_slots)

if remaining_slots < 0:
    print("参数错误")
elif remaining_slots > 0:
    print("有名额")
else:
    print("已满")
    