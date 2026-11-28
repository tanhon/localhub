def filter_by_district(activities: list, district: str) -> list:
    matches = []

    for activity in activities:
        if activity["district"] == district:
            matches.append(activity)

    return matches
