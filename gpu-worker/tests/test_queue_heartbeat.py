"""SCRUM-69: GPU heartbeat must be private, bounded and side-effect free."""
from types import SimpleNamespace
from unittest.mock import Mock

from app import queue_worker as queue


class TwoTicks:
    def __init__(self):
        self.ticks = 0

    def wait(self, timeout):
        assert timeout == 20
        self.ticks += 1
        return self.ticks > 1


def test_heartbeat_renews_one_claim_without_new_video_or_genapi(monkeypatch):
    client = Mock()
    client.post.return_value = SimpleNamespace(
        status_code=200, raise_for_status=lambda: None)
    monkeypatch.setattr(queue, "make_client", lambda: client)
    job_id = "d02ea4f7-4c18-4efd-88b6-dd58c086f4cf"
    queue.heartbeat_while_working(job_id, TwoTicks())
    client.post.assert_called_once_with(
        queue.PATH + "/jobs/" + job_id + "/heartbeat",
        params={"frames": 0, "total": 0}, timeout=(10, 15))
    client.close.assert_called_once()


def test_heartbeat_stops_when_server_releases_claim(monkeypatch):
    client = Mock()
    client.post.return_value = SimpleNamespace(status_code=409)
    monkeypatch.setattr(queue, "make_client", lambda: client)
    queue.heartbeat_while_working("d02ea4f7-4c18-4efd-88b6-dd58c086f4cf",
                                 TwoTicks())
    client.post.assert_called_once()
    client.close.assert_called_once()
