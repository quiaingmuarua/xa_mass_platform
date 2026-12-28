"""Create the ordinary repair client through the member API."""
from archives import require


def create_member(api, run, witness):
    path = "/api/v1/llm/members"
    body = dict(userId="consumer", displayName="Repair consumer")
    user = api.http(run.url, path, body, expected=201)["accessKey"]
    witness.add_credentials({"consumer": user})
    me = api.http(run.url, "/api/v1/me", key=user)
    require(me["role"]["permissions"] == ["chat.use"] and me["projectIds"] == ["chat"]
            and not me["workerProvider"], "Incorrect member grants")
    api.http(run.url, path, body, key=user, expected=403)
    api.http(run.url, "/api/v1/llm/usage?scope=global", key=user, expected=403)
    return user
