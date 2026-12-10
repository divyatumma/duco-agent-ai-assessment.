from api_client import DuCOApiClient


def main() -> int:
    client = DuCOApiClient()
    try:
        result = client.health()
    except RuntimeError as error:
        print("Backend connection failed:")
        print(error)
        return 1

    print("Backend connection successful:")
    print(result)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
