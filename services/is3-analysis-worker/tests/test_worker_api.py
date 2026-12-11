import base64
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import secrets
from threading import Thread

import pytest
from fastapi.testclient import TestClient

from app.main import create_app


def sample():
    data = b"station,pointId,displacement,baseline\n0,A,0.2,0.1\n10,B,0.8,0.3\n"
    return {"jobId": "QA-JOB", "projectId": "PRJ-QA", "operatorId": "IS3-PROFILE",
            "version": "1", "data": base64.b64encode(data).decode(), "parameters": {"unit": "mm"}}


def test_internal_auth_and_metrics_follow_real_results():
    token = secrets.token_urlsafe(24)
    with TestClient(create_app(token=token)) as client:
        status = "/internal/analysis/v1/status"
        assert client.get(status).status_code == 401
        headers = {"Authorization": "Bearer " + token}
        assert client.get(status, headers=headers).json()["finishedLastHour"] == 0
        output = client.post("/internal/analysis/v1/run", headers=headers, json=sample())
        assert output.status_code == 200
        assert output.json()["sections"][1]["change"] == 0.5
        metrics = client.get(status, headers=headers).json()
        assert metrics["finishedLastHour"] == 1
        assert metrics["diskFreeBytes"] > 0
        assert metrics["cpuCapacity"] > 0


@pytest.mark.parametrize("channel", ["http", "docker"])
def test_only_configured_solver_and_idempotency_identifier_are_used(channel):
    credential = secrets.token_urlsafe(24)
    inbound = []

    class Solver(BaseHTTPRequestHandler):
        def do_POST(self):
            body = json.loads(self.rfile.read(int(self.headers["content-length"])))
            inbound.append((self.path, self.headers["Idempotency-Key"], self.headers["Authorization"], body))
            if len(inbound) == 1:
                self.send_response(503)
                self.end_headers()
                return
            response = b'{"kind":"profile","sections":[{"station":0,"change":0.1}]}'
            self.send_response(200)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(response)))
            self.end_headers()
            self.wfile.write(response)

        def log_message(self, format, *args):
            pass

    with ThreadingHTTPServer(("127.0.0.1", 0), Solver) as server:
        thread = Thread(target=server.serve_forever, daemon=True)
        thread.start()
        try:
            location = f"http://127.0.0.1:{server.server_port}/solve"
            node_token = secrets.token_urlsafe(24)
            profiles = json.dumps([{"profileId": "solver-v1", "transport": channel, "internal": True,
                                    "endpoint": location, "token": credential}])
            with TestClient(create_app(token=node_token, solver_profiles=profiles)) as client:
                headers = {"Authorization": "Bearer " + node_token}
                listing = client.get("/internal/analysis/v1/profiles", headers=headers).json()
                assert listing == [{"profileId": "solver-v1", "transport": channel, "label": "solver-v1"}]
                payload = {**sample(), "operatorId": "PROFILE-EXT", "profileId": "unknown"}
                assert client.post("/internal/analysis/v1/run", headers=headers, json=payload).status_code == 422
                assert inbound == []
                payload["profileId"] = "solver-v1"
                assert client.post("/internal/analysis/v1/run", headers=headers, json=payload).status_code == 503
                result = client.post("/internal/analysis/v1/run", headers=headers, json=payload)
                assert result.json()["kind"] == "profile"
                assert [receipt[:3] for receipt in inbound] == [("/solve", "QA-JOB", "Bearer " + credential)] * 2
                assert all(receipt[3]["projectId"] == "PRJ-QA" and "profileId" not in receipt[3] for receipt in inbound)
        finally:
            server.shutdown()
            thread.join(timeout=3)
