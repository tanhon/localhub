def filter_by_district(activities, district):
    matches = []

    for activity in activities:
        if activity["district"] == district:

            matches.append(activity)

    return matches


activities = [
    {"title": "周末羽毛球", "district": "青羊区"},
    {"title": "夜间骑行", "district": "武侯区"},
    {"title": "图书交换", "district": "青羊区"},
]

print(filter_by_district(activities, "青羊区"))

print(filter_by_district(activities, "武侯区"))

print(filter_by_district(activities, "锦江区"))
