import os
from typing import Any, Mapping
from urllib.parse import quote

import requests


class DuCOApiClient:
    _MAX_ERROR_BODY_LENGTH = 500

    def __init__(self, base_url: str | None = None, timeout: float = 10.0):
        if base_url is None:
            base_url = os.environ.get("DUCO_API_BASE_URL", "http://localhost:8080")
        self.base_url = base_url.rstrip("/")
        self.timeout = timeout
        self._session = requests.Session()

    def _request(
        self,
        method: str,
        path: str,
        payload: Mapping[str, Any] | None = None,
    ) -> Any:
        try:
            response = self._session.request(
                method,
                f"{self.base_url}{path}",
                json=payload,
                timeout=self.timeout,
            )
            response.raise_for_status()
            if not response.content:
                return None
            try:
                return response.json()
            except ValueError as exc:
                raise RuntimeError(
                    f"DuCO API returned invalid JSON: {method} {path}"
                ) from exc
        except requests.HTTPError as exc:
            response = exc.response
            status = response.status_code if response is not None else "unknown"
            body = response.text.strip() if response is not None else ""
            if len(body) > self._MAX_ERROR_BODY_LENGTH:
                body = f"{body[:self._MAX_ERROR_BODY_LENGTH]}..."
            detail = f": {body}" if body else ""
            raise RuntimeError(
                f"DuCO API request failed: {method} {path}: "
                f"HTTP {status}{detail}"
            ) from exc
        except requests.RequestException as exc:
            raise RuntimeError(
                f"DuCO API request failed: {method} {path}: {exc}"
            ) from exc

    def health(self) -> Any:
        return self._request("GET", "/api/health")

    def get_policies(self, patient_id: str) -> Any:
        return self._request("GET", f"/api/policies/{quote(patient_id, safe='')}")

    def get_cob(self, patient_id: str) -> Any:
        return self._request("GET", f"/api/cob/{quote(patient_id, safe='')}")

    def analyze_claim(self, claim_payload: Mapping[str, Any]) -> Any:
        return self._request(
            "POST",
            "/api/claims/analyze",
            payload=claim_payload,
        )

    def get_claim_result(self, claim_id: str) -> Any:
        return self._request(
            "GET",
            f"/api/claims/{quote(claim_id, safe='')}/result",
        )

    def generate_letters(self, claim_id: str) -> Any:
        return self._request(
            "POST",
            f"/api/claims/{quote(claim_id, safe='')}/letters",
        )