# 也可以是 from activity_filters import filter_by_district，导入指定的函数或变量名
import activity_filters


activities = [
    {"title": "周末羽毛球", "district": "青羊区"},
    {"title": "夜间骑行", "district": "武侯区"},
    {"title": "图书交换", "district": "青羊区"},
]

matches = activity_filters.filter_by_district(activities, "青羊区")

print(matches)