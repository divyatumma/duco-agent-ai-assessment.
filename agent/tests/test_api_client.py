import os
import unittest
from unittest.mock import Mock, patch

import requests

from api_client import DuCOApiClient


class DuCOApiClientTests(unittest.TestCase):
    def setUp(self) -> None:
        self.client = DuCOApiClient("http://localhost:8080")
        self.client._session.request = Mock()

    def test_base_url_defaults_to_localhost_when_environment_is_unset(self) -> None:
        with patch.dict(os.environ, {}, clear=True):
            client = DuCOApiClient()

        self.assertEqual(client.base_url, "http://localhost:8080")

    def test_base_url_uses_environment_variable_when_not_passed(self) -> None:
        with patch.dict(os.environ, {"DUCO_API_BASE_URL": "http://backend.example/"}):
            client = DuCOApiClient()

        self.assertEqual(client.base_url, "http://backend.example")

    def test_explicit_base_url_takes_precedence_over_environment(self) -> None:
        with patch.dict(os.environ, {"DUCO_API_BASE_URL": "http://env.example"}):
            client = DuCOApiClient("http://explicit.example/")

        self.assertEqual(client.base_url, "http://explicit.example")

    def test_path_identifier_is_encoded_as_a_raw_value(self) -> None:
        response = requests.Response()
        response.status_code = 200
        response._content = b'{"ok": true}'
        self.client._session.request.return_value = response

        self.client.get_cob("patient id/part")

        request_url = self.client._session.request.call_args.args[1]
        self.assertEqual(
            request_url,
            "http://localhost:8080/api/cob/patient%20id%2Fpart",
        )

    def test_http_error_includes_trimmed_response_body(self) -> None:
        response = requests.Response()
        response.status_code = 400
        response._content = b'  {"error":"patientId must not be blank"}  '
        response.url = "http://localhost:8080/api/cob/%20"
        self.client._session.request.return_value = response

        with self.assertRaisesRegex(
            RuntimeError,
            r"HTTP 400: \{\"error\":\"patientId must not be blank\"\}",
        ):
            self.client.get_cob(" ")

    def test_http_error_response_body_is_bounded(self) -> None:
        response = requests.Response()
        response.status_code = 500
        response._content = b"x" * 600
        response.url = "http://localhost:8080/api/health"
        self.client._session.request.return_value = response

        with self.assertRaises(RuntimeError) as raised:
            self.client.health()

        detail = str(raised.exception).split("HTTP 500: ", 1)[1]
        self.assertEqual(len(detail), 503)
        self.assertTrue(detail.endswith("..."))

    def test_successful_non_json_response_is_rejected(self) -> None:
        response = requests.Response()
        response.status_code = 200
        response._content = b"OK"
        self.client._session.request.return_value = response

        with self.assertRaisesRegex(RuntimeError, "returned invalid JSON"):
            self.client.health()


if __name__ == "__main__":
    unittest.main()
