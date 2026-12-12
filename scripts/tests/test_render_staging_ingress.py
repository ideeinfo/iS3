import importlib.util
from pathlib import Path
import unittest
import re


WORKSPACE = Path(__file__).resolve().parents[2]
SPEC = importlib.util.spec_from_file_location(
    "render_staging_ingress", WORKSPACE / "scripts/render-staging-ingress.py"
)
ingress = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(ingress)


class StagingIngressTest(unittest.TestCase):
    def setUp(self):
        self.production = (
            WORKSPACE / "deploy/nginx/is3.ontobase.ai.13b-public.conf"
        ).read_text(encoding="utf-8")
        self.hostname = "staging.example.com"

    def test_uses_the_same_public_policy(self):
        staging = ingress.render(self.production, self.hostname)
        self.assertEqual(
            staging.split("map $request_method $is3_lan_peer")[0],
            self.production.split("geo $realip_remote_addr $is3_lan_peer")[0],
        )
        self.assertIn("map $request_method $is3_lan_peer {\n    default 0;\n}", staging)
        self.assertIn("add_header Cache-Control $is3_api_cache_control always;", staging)
        cache = staging.split('map "$request_method:$uri" $is3_api_cache_control {', 1)[1].split('}', 1)[0]
        self.assertIn('default "private, no-store";', cache)
        rules = re.findall(r'"~([^"]+)" "([^"]+)";', cache)
        self.assertEqual(len(rules), 1)
        for prefix in ("api", "poc"):
            path = f"/{prefix}/v1/assets/FILE/versions/v1/entries/child"
            for method in ("GET", "HEAD", "POST", "DELETE", "PUT"):
                for target in (path, path.rsplit("/entries", 1)[0], f"/{prefix}/v1/auth/me"):
                    value = next((v for pattern, v in rules if re.fullmatch(pattern, f"{method}:{target}")), "private, no-store")
                    immutable = method in ("GET", "HEAD") and target == path
                    self.assertEqual(value, "private, max-age=3600, immutable" if immutable else "private, no-store")
        self.assertNotIn("192.168.0.0/16", staging)

    def test_only_connects_to_staging_upstreams(self):
        staging = ingress.render(self.production, self.hostname)
        for text in (
            "listen 80 default_server;",
            "server_name staging.example.com;",
            "server is3-base-api:8080;",
            "server is3-web:80;",
            "proxy_pass http://staging_api$is3_ingress_uri;",
            "proxy_pass http://staging_web$is3_ingress_uri;",
        ):
            self.assertIn(text, staging)
        self.assertNotIn("is3.ontobase.ai", staging)
        self.assertNotIn("ssl_certificate", staging)
        self.assertNotIn("127.0.0.1", staging)

    def test_rejects_unexpected_hosts_and_policy_changes(self):
        for hostname in ("is3.ontobase.ai", "localhost", "staging.example.com;"):
            with self.subTest(hostname=hostname), self.assertRaises(ValueError):
                ingress.render(self.production, hostname)
        altered = self.production.replace(":28381", ":28391")
        with self.assertRaises(ValueError):
            ingress.render(altered, self.hostname)


if __name__ == "__main__":
    unittest.main()
