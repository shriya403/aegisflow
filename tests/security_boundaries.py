#!/usr/bin/env python3
"""Authorization regression tests against a running, disposable local AegisFlow instance."""

import argparse
from dataclasses import dataclass
from http.cookies import SimpleCookie
import json
import secrets
import unittest
from urllib.error import HTTPError
from urllib.parse import urlsplit
from urllib.request import HTTPRedirectHandler, ProxyHandler, Request, build_opener
from uuid import UUID


class NoRedirects(HTTPRedirectHandler):
    def redirect_request(self, *args):
        return None


@dataclass
class Reply:
    status: int
    data: object
    headers: object


class Client:
    def __init__(self, origin):
        self.origin = origin
        self.cookie = ""
        self.opener = build_opener(ProxyHandler({}), NoRedirects())

    def call(self, method, path, data=None, headers=None):
        payload = None if data is None else json.dumps(data).encode()
        request = Request(self.origin + path, method=method, data=payload, headers={
            "Content-Type": "application/json",
            **({"Cookie": self.cookie} if self.cookie else {}),
            **(headers or {}),
        })
        try:
            response = self.opener.open(request, timeout=10)
        except HTTPError as exc:
            response = exc
        with response:
            body = response.read()
            try:
                parsed = json.loads(body) if body else None
            except (ValueError, UnicodeDecodeError):
                parsed = None
            return Reply(response.status, parsed, response.headers)

    def api(self, method, path, data=None, headers=None):
        return self.call(method, "/api/v1" + path, data, headers)

    def session(self, path, body):
        response = self.api("POST", path, body)
        if response.status not in (200, 201):
            raise AssertionError(f"{path} returned HTTP {response.status}")
        parsed = SimpleCookie()
        for header in response.headers.get_all("Set-Cookie", []):
            parsed.load(header)
        cookie = parsed.get("aegis_session")
        if not cookie or not cookie.value:
            raise AssertionError("authentication response missing session cookie")
        self.cookie = f"{cookie.key}={cookie.value}"
        return cookie, response


def keys_in(value):
    if isinstance(value, dict):
        for key, child in value.items():
            yield key.lower()
            yield from keys_in(child)
    elif isinstance(value, list):
        for child in value:
            yield from keys_in(child)


def graph(name):
    return {"name": name, "nodes": [{"id": "review", "type": "APPROVAL"}], "edges": []}


class Boundaries(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.public = Client(ORIGIN)
        cls.owner = Client(ORIGIN)
        cls.other = Client(ORIGIN)
        cls.owner_cookie, cls.entry = cls.owner.session("/auth/demo", {})
        cls.other.session("/auth/demo", {})
        cls.label = "auth-regression-" + secrets.token_hex(5)
        flow = cls.owner.api("POST", "/workflows", graph(cls.label))
        if flow.status not in (200, 201):
            raise AssertionError(f"fixture creation failed with HTTP {flow.status}")
        cls.workflow = str(UUID(flow.data["id"]))
        launched = cls.owner.api("POST", f"/workflows/{cls.workflow}/run", {})
        if launched.status not in (200, 201, 202):
            raise AssertionError(f"fixture execution failed with HTTP {launched.status}")
        cls.execution = str(UUID(launched.data["id"]))
        cls.accounts = {}
        for role in ("VIEWER", "WORKFLOW_DESIGNER", "OPERATOR", "APPROVER"):
            member = {"username": cls.label + "-" + role.lower(), "password": secrets.token_urlsafe(24)}
            enrolled = cls.owner.api("POST", "/auth/members", {**member, "role": role})
            if enrolled.status not in (200, 201):
                raise AssertionError(f"could not provision {role}, HTTP {enrolled.status}")
            client = Client(ORIGIN)
            _, login = client.session("/auth/login", member)
            if login.data["role"] != role or member["password"] in str(login.data):
                raise AssertionError(f"incorrect session projection for {role}")
            cls.accounts[role] = client


    @classmethod
    def tearDownClass(cls):
        cls.owner.api("POST", f"/executions/{cls.execution}/cancel", {})
        for client in (cls.owner, cls.other, *cls.accounts.values()):
            client.api("POST", "/auth/logout", {})

    def test_public_access(self):
        for route in ("/auth/me", "/workflows", "/executions", "/events", "/workers", "/audit"):
            with self.subTest(route=route):
                response = self.public.api("GET", route)
                self.assertEqual(response.status, 401)
                self.assertNotIn(self.label, str(response.data))

    def test_cookie_and_headers(self):
        cookie = self.owner_cookie
        self.assertTrue(cookie["httponly"])
        self.assertEqual(cookie["samesite"].lower(), "strict")
        self.assertGreater(int(cookie["max-age"]), 0)
        self.assertLessEqual(int(cookie["max-age"]), 3600)
        if ORIGIN.startswith("https://"):
            self.assertTrue(cookie["secure"])
        self.assertFalse(cookie.value in str(self.entry.data), "cookie appeared in JSON")
        response = self.owner.api("GET", "/auth/me")
        self.assertEqual(response.status, 200)
        UUID(response.headers["X-Request-Id"])
        self.assertIn("no-store", response.headers["Cache-Control"] or "")
        self.assertEqual(response.headers["X-Content-Type-Options"], "nosniff")

    def test_workflow_and_execution_isolation(self):
        operations = [
            ("GET", "/workflows/" + self.workflow, None),
            ("POST", "/workflows/" + self.workflow + "/run", {}),
            ("GET", "/executions/" + self.execution, None),
            ("POST", "/executions/" + self.execution + "/cancel", {}),
            ("POST", "/executions/" + self.execution + "/approve/review", {}),
        ]
        for method, path, data in operations:
            with self.subTest(method=method, path=path):
                response = self.other.api(method, path, data)
                self.assertEqual(response.status, 404)
                self.assertNotIn(self.label, str(response.data))
        owner_view = self.owner.api("GET", "/executions/" + self.execution)
        self.assertEqual(owner_view.status, 200)
        self.assertNotEqual(owner_view.data["status"], "CANCELLED")

    def test_workspace_feeds(self):
        for path in ("/workflows", "/executions", "/events", "/audit"):
            with self.subTest(path=path):
                response = self.other.api("GET", path)
                self.assertEqual(response.status, 200)
                self.assertNotIn(self.workflow, str(response.data))
                self.assertNotIn(self.execution, str(response.data))
                self.assertNotIn(self.label, str(response.data))

    def test_browser_mutation_boundary(self):
        for mime in ("text/plain", "application/x-www-form-urlencoded", "multipart/form-data"):
            with self.subTest(mime=mime):
                res = self.owner.api("POST", "/workflows", graph("wrong-mime"), {"Content-Type": mime})
                self.assertEqual(res.status, 415)
        preflight = self.public.api("OPTIONS", "/workflows", headers={
            "Origin": "http://example.invalid",
            "Access-Control-Request-Method": "POST",
            "Access-Control-Request-Headers": "content-type",
        })
        self.assertIsNone(preflight.headers.get("Access-Control-Allow-Origin"))

    def test_engine_input_limits(self):
        invalid = [
            dict(graph("oversized"), nodes=[{"id": f"item_{i}", "type": "DELAY"} for i in range(129)]),
            dict(graph("unknown handler"), nodes=[{"id": "first", "type": "UNKNOWN"}]),
            dict(graph("cycle"), edges=[{"from": "review", "to": "review"}]),
            dict(graph("bound"), nodes=[{"id": "wait", "type": "DELAY", "durationMs": 120001}]),
        ]
        for definition in invalid:
            with self.subTest(definition=definition["name"]):
                response = self.owner.api("POST", "/workflows", definition)
                self.assertEqual(response.status, 400)
                self.assertNotIn("stacktrace", str(response.data).lower())

    def test_public_projections(self):
        forbidden = {"password", "password_hash", "digest", "fence", "token", "secret", "authorization"}
        for route in ("/auth/me", "/events", "/audit", "/workers", "/executions/" + self.execution):
            with self.subTest(route=route):
                response = self.owner.api("GET", route)
                self.assertEqual(response.status, 200)
                self.assertFalse(forbidden.intersection(keys_in(response.data)),
                                 "unexpected credential or lease field in response")
                self.assertFalse(self.owner_cookie.value in str(response.data), "cookie appeared in response")

    def test_tenant_event_stream(self):
        flow = self.other.api("POST", "/workflows", graph("Stream isolation fixture"))
        self.assertIn(flow.status, (200, 201))
        launched = self.other.api("POST", f"/workflows/{flow.data['id']}/run", {})
        self.assertIn(launched.status, (200, 201, 202))
        own_run = str(UUID(launched.data["id"]))
        try:
            request = Request(ORIGIN + "/api/v1/events/stream?after=0",
                              headers={"Accept": "text/event-stream", "Cookie": self.other.cookie})
            with self.other.opener.open(request, timeout=8) as stream:
                self.assertEqual(stream.headers.get_content_type(), "text/event-stream")
                observed = []
                for _ in range(30):
                    line = stream.readline().decode()
                    self.assertTrue(line, "stream closed before returning the fixture")
                    if line.startswith("data:"):
                        event = json.loads(line[5:].strip())
                        self.assertNotEqual(event["run_id"], self.execution)
                        observed.append(event["run_id"])
                        if event["run_id"] == own_run:
                            break
                self.assertIn(own_run, observed)
        finally:
            self.other.api("POST", f"/executions/{own_run}/cancel", {})

    def test_metrics_credentials_separate_from_browser(self):
        for client in (self.public, self.owner):
            response = client.call("GET", "/actuator/prometheus")
            self.assertIn(response.status, (401, 403))

    def test_invalid_member_and_login_dto(self):
        missing_role = {"username": self.label + "-unused", "password": secrets.token_urlsafe(24)}
        response = self.owner.api("POST", "/auth/members", missing_role)
        self.assertEqual(response.status, 400)
        response = self.owner.api("POST", "/auth/members", {**missing_role, "role": "PLATFORM_ADMIN"})
        self.assertEqual(response.status, 400)
        for password in (secrets.token_urlsafe(24), "a" * 73):
            with self.subTest(password_bytes=len(password)):
                response = self.public.api("POST", "/auth/login",
                                           {"username": self.label + "-viewer", "password": password})
                self.assertEqual(response.status, 401)
                self.assertFalse(password in str(response.data))

    def test_roles_deny_unassigned_capabilities(self):
        valid_member = {"username": self.label + "-new", "password": secrets.token_urlsafe(24), "role": "VIEWER"}
        for role, client in self.accounts.items():
            with self.subTest(role=role, action="manage members"):
                self.assertEqual(client.api("POST", "/auth/members", valid_member).status, 403)
            with self.subTest(role=role, action="view workflow"):
                self.assertEqual(client.api("GET", f"/workflows/{self.workflow}").status, 200)
            if role != "WORKFLOW_DESIGNER":
                with self.subTest(role=role, action="save"):
                    self.assertEqual(client.api("POST", "/workflows", graph(self.label)).status, 403)
            if role in ("APPROVER", "VIEWER"):
                with self.subTest(role=role, action="submit"):
                    self.assertEqual(client.api("POST", f"/workflows/{self.workflow}/run", {}).status, 403)
            if role != "APPROVER":
                with self.subTest(role=role, action="approve"):
                    self.assertEqual(client.api("POST", f"/executions/{self.execution}/approve/review", {}).status, 403)
            if role != "OPERATOR":
                with self.subTest(role=role, action="cancel"):
                    self.assertEqual(client.api("POST", f"/executions/{self.execution}/cancel", {}).status, 403)

    def test_role_handoff(self):
        created = self.accounts["WORKFLOW_DESIGNER"].api("POST", "/workflows", graph("Approval handoff"))
        self.assertIn(created.status, (200, 201))
        workflow = str(UUID(created.data["id"]))
        launched = self.accounts["OPERATOR"].api("POST", f"/workflows/{workflow}/run", {})
        self.assertIn(launched.status, (200, 201, 202))
        execution = str(UUID(launched.data["id"]))
        approved = self.accounts["APPROVER"].api("POST", f"/executions/{execution}/approve/review", {})
        self.assertIn(approved.status, (200, 204))
        result = self.accounts["VIEWER"].api("GET", "/executions/" + execution)
        self.assertEqual(result.status, 200)
        self.assertEqual(result.data["status"], "SUCCEEDED")

    def test_logout_revokes_session(self):
        subject = Client(ORIGIN)
        subject.session("/auth/demo", {})
        self.assertEqual(subject.api("GET", "/auth/me").status, 200)
        self.assertIn(subject.api("POST", "/auth/logout", {}).status, (200, 204))
        self.assertEqual(subject.api("GET", "/auth/me").status, 401)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--url", default="http://127.0.0.1:8090",
                        help="Direct backend origin. Requires an enabled demo profile.")
    args = parser.parse_args()
    origin = urlsplit(args.url)
    if origin.hostname not in ("localhost", "127.0.0.1", "::1") or origin.path.strip("/") or origin.scheme not in ("http", "https"):
        parser.error("use the origin of a local, disposable control plane")
    ORIGIN = args.url.rstrip("/")
    unittest.main(argv=["security_boundaries"], verbosity=2)
