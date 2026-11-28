raw_slots = "10"

try:
    remaining_slots = int(raw_slots)
    print("剩余名额", remaining_slots)
except ValueError:
    print("请输入整数")
