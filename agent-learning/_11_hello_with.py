try:
    with open("activity_titles.txt", encoding="utf-8") as activity_file:
        titles = activity_file.read()
    print(titles)
except FileNotFoundError:
    print("找不到活动名单文件")
except OSError: 
    print("无效参数")
