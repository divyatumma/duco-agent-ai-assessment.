import argparse
import json

from api_client import DuCOApiClient


def main() -> int:
    parser = argparse.ArgumentParser(
        description="Print policy and COB responses for verified patient IDs."
    )
    parser.add_argument(
        "patient_ids",
        nargs="+",
        help="Patient IDs present in the backend's verified policy data.",
    )
    args = parser.parse_args()

    client = DuCOApiClient()
    request_failed = False

    for patient_id in args.patient_ids:
        print(f"\n--- Policies for {patient_id} ---")
        try:
            result = client.get_policies(patient_id)
            print(json.dumps(result, indent=2))
        except RuntimeError as error:
            print(error)
            request_failed = True

        print(f"\n--- COB for {patient_id} ---")
        try:
            result = client.get_cob(patient_id)
            print(json.dumps(result, indent=2))
        except RuntimeError as error:
            print(error)
            request_failed = True

    return 1 if request_failed else 0


if __name__ == "__main__":
    raise SystemExit(main())
