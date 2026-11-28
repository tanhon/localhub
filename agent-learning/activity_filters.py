def filter_by_district(activities, district):
    matches = []

    for activity in activities:
        if activity["district"] == district:
            matches.append(activity)

    return matches
