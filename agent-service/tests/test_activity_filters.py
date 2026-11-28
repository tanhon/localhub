import pytest

from activity_filters import filter_by_district


@pytest.fixture
def sample_activities():
    return [
        {"title": "周末羽毛球", "district": "青羊区"},
        {"title": "夜间骑行", "district": "武侯区"},
        {"title": "图书交换", "district": "青羊区"},
    ]
       
    


def test_filter_by_returns_all_matches_in_order(sample_activities):
    result = filter_by_district(sample_activities, "青羊区")
    assert result == [sample_activities[0], sample_activities[2]]

def test_filter_by_returns_empty_list_when_no_match(sample_activities):
    result = filter_by_district(sample_activities, "锦江区")
    assert result == []
  