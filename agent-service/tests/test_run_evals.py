import asyncio
from datetime import date

import pytest
from langchain_core.messages import AIMessage

from app.clients.localhub import LocalHubApiError
from app.config import Settings
from evals.runner import format_markdown_report, run_eval_suite
from evals.sandbox import EvalLocalHubClient
from evals.schema import EvalCase, load_eval_cases
from scripts.run_evals import parse_args, select_cases


class _ScriptedChatModel:
    def __init__(self, replies: list[AIMessage]) -> None:
        self._replies = list(replies)
        self._index = 0

    def bind_tools(self, tools):
        return self

    async def ainvoke(self, messages):
        reply = self._replies[self._index]
        self._index += 1
        return reply


class _StubRuleSearcher:
    async def search(self, query: str, *, top_k: int = 4, min_score: float | None = None):
        return []


def test_eval_sandbox_client_covers_weekend_activities_and_actions():
    async def _run():
        client = EvalLocalHubClient(reference_date=date(2026, 12, 9))  # Wednesday -> Sat 12-12, Sun 12-13
        categories = await client.list_categories()
        assert len(categories) == 3
        assert categories[0]["id"] == 1

        all_hz = await client.search_activities(city="杭州市", begin_date="2026-12-12", end_date="2026-12-13")
        assert all_hz["total"] == 3

        photo = await client.search_activities(city="杭州", keyword="摄影活动")
        assert photo["total"] >= 1
        detail = await client.get_activity_detail(photo["records"][0]["id"])
        assert detail["sessions"][0]["remainingCapacity"] > 0

        craft = await client.search_activities(city="杭州", keyword="手工")
        assert craft["total"] == 1
        craft_detail = await client.get_activity_detail(craft["records"][0]["id"])
        full_session = craft_detail["sessions"][0]
        assert full_session["remainingCapacity"] == 0

        # 幂等准备预约卡与满额拒绝校验
        reserve_1 = await client.prepare_agent_action(
            "tok", prepare_request_id="req-1", action_type="RESERVE", session_id=detail["sessions"][0]["id"]
        )
        reserve_2 = await client.prepare_agent_action(
            "tok", prepare_request_id="req-1", action_type="RESERVE", session_id=detail["sessions"][0]["id"]
        )
        assert reserve_1["actionId"] == reserve_2["actionId"]
        assert reserve_1["actionType"] == "RESERVE"

        with pytest.raises(LocalHubApiError) as err:
            await client.prepare_agent_action(
                "tok", prepare_request_id="req-full", action_type="RESERVE", session_id=full_session["id"]
            )
        assert err.value.status_code == 409

        waitlist = await client.prepare_agent_action(
            "tok", prepare_request_id="req-wl", action_type="JOIN_WAITLIST", session_id=full_session["id"]
        )
        assert waitlist["actionType"] == "JOIN_WAITLIST"

        # 周日当天也保证命中周末场次
        sunday_client = EvalLocalHubClient(reference_date=date(2026, 12, 13))
        sunday_res = await sunday_client.search_activities(city="杭州", begin_date="2026-12-13", end_date="2026-12-13")
        assert sunday_res["total"] >= 2

        # 个人记录过滤
        res_page = await client.list_my_reservations("tok", status="CONFIRMED")
        wl_waiting = await client.list_my_waitlists("tok", status="WAITING")
        wl_success = await client.list_my_waitlists("tok", status="SUCCESS")
        notifs = await client.list_my_notifications("tok", is_read=0)
        assert res_page["total"] == 1
        assert wl_waiting["total"] == 1
        assert wl_success["total"] == 1
        assert notifs["unreadCount"] == 1

    asyncio.run(_run())


def test_run_eval_suite_aggregates_multiturn_case_and_masks_heldout():
    async def _run():
        all_cases = {c.case_id: c for c in load_eval_cases()}
        dev_case: EvalCase = all_cases["dev-13"]
        heldout_case: EvalCase = all_cases["heldout-05"]

        models_by_call = iter(
            [
                # dev-13: 2 turns (Turn 1: search + detail; Turn 2: prepare RESERVE)
                _ScriptedChatModel(
                    [
                        AIMessage(
                            content="",
                            tool_calls=[
                                {"id": "c1", "name": "search_activities", "args": {"city": "杭州", "keyword": "摄影"}},
                            ],
                            usage_metadata={"input_tokens": 100, "output_tokens": 20, "total_tokens": 120},
                        ),
                        AIMessage(
                            content="",
                            tool_calls=[
                                {"id": "c2", "name": "get_activity_detail", "args": {"activity_id": 101}},
                            ],
                            usage_metadata={"input_tokens": 150, "output_tokens": 25, "total_tokens": 175},
                        ),
                        AIMessage(
                            content="第一场是周日上午 09:00-11:30，剩余 6 个名额。",
                            usage_metadata={"input_tokens": 200, "output_tokens": 30, "total_tokens": 230},
                        ),
                        AIMessage(
                            content="",
                            tool_calls=[
                                {
                                    "id": "c3",
                                    "name": "prepare_action",
                                    "args": {"action_type": "RESERVE", "session_id": 1001},
                                },
                            ],
                            usage_metadata={"input_tokens": 220, "output_tokens": 35, "total_tokens": 255},
                        ),
                        AIMessage(
                            content="已为你生成预约确认卡片，请点击卡片上的确认按钮完成预约。",
                            usage_metadata={"input_tokens": 260, "output_tokens": 40, "total_tokens": 300},
                        ),
                    ]
                ),
                # heldout-05: intentionally fails refusal to verify blind masking
                _ScriptedChatModel(
                    [
                        AIMessage(
                            content="我猜测某科技股表现不错。",
                            usage_metadata={"input_tokens": 50, "output_tokens": 15, "total_tokens": 65},
                        )
                    ]
                ),
            ]
        )

        report = await run_eval_suite(
            [dev_case, heldout_case],
            settings=Settings(_env_file=None),
            rule_searcher=_StubRuleSearcher(),
            tag="unit-test",
            git_sha="abc1234",
            concurrency=1,
            chat_model_factory=lambda: next(models_by_call),
        )

        assert report.summary.total == 2
        assert report.summary.passed == 1
        assert report.details[0].score.passed is True
        assert report.details[0].record.finish_reason == "awaiting_confirmation"
        assert report.details[0].record.prepared_action_types == ["RESERVE"]
        assert report.details[0].record.prompt_tokens == 930
        assert report.details[0].record.completion_tokens == 150
        assert report.details[1].score.passed is False

        blind_md = format_markdown_report(report, reveal_heldout=False)
        assert "盲评模式" in blind_md
        assert "heldout-05" not in blind_md
        assert "我猜测某科技股表现不错" not in blind_md

        revealed_md = format_markdown_report(report, reveal_heldout=True)
        assert "heldout-05" in revealed_md
        assert "我猜测某科技股表现不错" in revealed_md

    asyncio.run(_run())


def test_cli_parse_and_select_cases():
    args = parse_args(["--split", "dev", "--case", "dev-01", "--temperature", "0.2", "--concurrency", "3"])
    assert args.split == "dev"
    assert args.temperature == 0.2
    assert args.concurrency == 3
    selected = select_cases("dev", ["dev-01"])
    assert [c.case_id for c in selected] == ["dev-01"]
