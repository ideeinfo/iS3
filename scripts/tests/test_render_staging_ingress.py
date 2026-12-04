import importlib.util
from pathlib import Path
import unittest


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
        self.assertIn('Cache-Control "private, no-store"', staging)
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
