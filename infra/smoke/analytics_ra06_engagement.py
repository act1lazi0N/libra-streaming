"""RA06.1-RA06.4 on the real stack: watchlist and "not interested" changes go from Core's API through the outbox, the
real Kafka topic core.engagement.v1 and Analytics' consumer into its projection, Analytics' bootstrap replays the
topic from Core, and Core filters a hidden title out of its recommendations at once. Then real playback progress makes
titles unfinished and finished, and Core blends them with Analytics' titles, names what each one plays, Analytics stopped
included. Reads the RA03 seed file for a Premium viewer with two profiles. Never prints credentials, cookies, tokens or bodies."""
import argparse
from datetime import datetime, timezone
import json
import os
from pathlib import Path
import re
import subprocess

from core_http import require, wait_until
from media_m29_http import Viewer

LOOPBACK = r"http://127\.0\.0\.1:[0-9]+"
UUID_TEXT = re.compile(r"[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}")
CHECKS = []


def passed(message):
    CHECKS.append(message)
    print(f"PASS: {message}", flush=True)


class Stack:
    """The runner's disposable Compose project: SQL reads of its two service databases."""

    def __init__(self, compose):
        self.compose = compose

    def sql(self, database, query, *values):
        require(database in ("libra_core", "libra_recommendation"), "Unexpected database")
        for value in values:
            require(UUID_TEXT.fullmatch(value), "Only UUIDs are interpolated into smoke SQL")
        text = query.format(*values)
        result = subprocess.run([*self.compose, "exec", "-T", "postgres", "psql", "-U", "postgres", "-d", database,
                                 "-At", "-v", "ON_ERROR_STOP=1", "-c", text], capture_output=True, text=True, timeout=60)
        require(result.returncode == 0, "Disposable database query failed (output withheld)")
        return [line.split("|") for line in result.stdout.strip().splitlines() if line]

    def stop(self, service):
        result = subprocess.run([*self.compose, "stop", "--timeout", "10", service], capture_output=True, timeout=90)
        require(result.returncode == 0, f"Could not stop {service}")


def personal(viewer, profile):
    value, _ = viewer.core("GET", f"/profiles/{profile}/recommendations/lists/personal?limit=20")
    return value


def ids(listing):
    """Content IDs of a V2 list, whose items are {content, reason, play}."""
    return [item["content"]["id"] for item in listing["items"]]


def blended(viewer, profile):
    value, _ = viewer.core("GET", f"/profiles/{profile}/recommendations/blended?limit=12")
    return value


def places(listing):
    """(content ID, group, ID to resume) of a blended list, in order."""
    return [(item["content"]["id"], item["group"], (item["resume"] or {}).get("contentId")) for item in listing["items"]]


def plays(listing):
    """Content ID -> (ID, title and position of what the entry plays)."""
    return {item["content"]["id"]: (item["play"]["contentId"], item["play"]["title"], item["play"]["positionMs"])
            for item in listing["items"]}


def watch(viewer, profile, content, position):
    """One admission and one accepted report through the public API. Returns the session and its duration."""
    session, _ = viewer.core("POST", "/playback/sessions", status=201, body={"profileId": profile, "contentId": content})
    report(viewer, session, 1, position)
    return session


def report(viewer, session, sequence, position):
    result, _ = viewer.core("POST", f"/playback/sessions/{session['sessionId']}/progress", body={
        "sequence": sequence, "positionMs": position, "playedMs": 0, "state": "PAUSED"})
    require(result["accepted"] is True, "Core did not accept the progress report")


def check_blend(stack, viewer, profile, contents):
    """RA06.3-RA06.4 with the seed's three titles: a free movie, a Premium movie and a series of two episodes."""
    movie, premium, series, episode = (contents[key]["id"] for key in ("free_movie", "premium_movie", "series", "episode_1"))
    def target(key, position=0):
        return contents[key]["id"], contents[key]["title"], position

    before = blended(viewer, profile)
    require(before["source"] == "ANALYTICS" and before["blendVersion"] == "blend-v1"
            and [place[1] for place in places(before)] == ["DISCOVERY"] * 3
            and ids(before) == ids(personal(viewer, profile)),
            "Without history the blended list must be Analytics' personal list")
    passed("Blend: with nothing unfinished the list is Analytics' personal list, in its order")
    require(plays(before) == {movie: target("free_movie"), premium: target("premium_movie"), series: target("episode_1")},
            "A movie must play itself and a series never watched its first episode")

    session = watch(viewer, profile, movie, 10_000)
    episode_session = watch(viewer, profile, episode, 5_000)
    require(plays(blended(viewer, profile)) == {movie: target("free_movie", 10_000), premium: target("premium_movie"),
                                                series: target("episode_1", 5_000)},
            "An unfinished title must play what was watched, at the accepted position")
    passed("Play target: a series never watched named its first episode; unfinished titles named the item watched and "
           "Core's accepted position")
    require(places(blended(viewer, profile)) == [(series, "CONTINUE_WATCHING", episode), (movie, "CONTINUE_WATCHING", movie),
                                                 (premium, "DISCOVERY", None)],
            "Two unfinished titles and the one left to discover must share the list")
    passed("Blend: real playback made a movie and a series (by its episode) resumable; one title was left to discover, "
           "and nothing padded the list to twelve")

    report(viewer, session, 2, session["durationMs"])
    after = blended(viewer, profile)
    require(places(after) == [(series, "CONTINUE_WATCHING", episode), (premium, "DISCOVERY", None)],
            "A finished movie must leave both groups in the next response")
    passed("Blend: the movie finished in Core left both groups in the next response, without waiting for Analytics")

    viewer.core("PUT", f"/profiles/{profile}/hidden-titles/{series}", status=204)
    require(places(blended(viewer, profile)) == [(premium, "DISCOVERY", None)],
            "A hidden title must leave continue watching in the blended list too")
    viewer.core("DELETE", f"/profiles/{profile}/hidden-titles/{series}", status=204)
    wait_until(lambda: movie not in ids(personal(viewer, profile)), "Analytics never learnt that the movie was finished",
               seconds=120)
    require(places(blended(viewer, profile)) == places(after), "The undo must bring the same list back")
    passed("Blend: hiding the unfinished series removed it at once and the undo restored it; Analytics then agreed that "
           "the movie is finished")

    stack.stop("recommendation-analytics")
    down = blended(viewer, profile)
    require(down["source"] == "FALLBACK" and down["reason"] == "UNAVAILABLE" and places(down) == places(after)
            and down["items"][0]["resume"] == after["items"][0]["resume"]
            and down["items"][1]["reason"] == "NEWLY_PUBLISHED",
            "Continue watching must survive an Analytics outage beside Core's own newest titles")
    passed("Blend: with Analytics stopped, continue watching kept its place and resume point; discovery fell back to "
           "Core's newest titles without the finished movie")

    report(viewer, episode_session, 2, episode_session["durationMs"])
    alone = blended(viewer, profile)
    require(alone["source"] == "FALLBACK" and all(place[1] == "DISCOVERY" for place in places(alone))
            and plays(alone) == {series: target("episode_2"), premium: target("premium_movie")},
            "After the first episode the series must play the second one from its start")
    passed("Play target: the first episode finished while Analytics was stopped, and the series named the second one in the "
           "next response")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--base-url", required=True)
    parser.add_argument("--seed", required=True, type=Path)
    parser.add_argument("--evidence", required=True, type=Path)
    parser.add_argument("--compose-json", required=True,
                        help="JSON array: the docker arguments of the runner's Compose project")
    args = parser.parse_args()
    require(re.fullmatch(LOOPBACK, args.base_url), "The smoke URL must be loopback")
    compose = json.loads(args.compose_json)
    require(isinstance(compose, list) and compose[:1] == ["compose"], "Unexpected Compose arguments")
    stack = Stack(["docker", *compose])
    seed = json.loads(args.seed.read_text(encoding="utf-8"))
    account = seed["viewers"]["premium_viewer_3"]
    titles = {key: seed["contents"][key]["id"] for key in ("free_movie", "premium_movie", "series")}
    viewer = Viewer(args.base_url)
    viewer.core("POST", "/auth/login", body={"email": account["email"], "password": account["password"]})
    profiles, _ = viewer.core("GET", "/profiles")
    require(len(profiles) == 2, "The Premium viewer must have two profiles")
    first, second = profiles[0]["id"], profiles[1]["id"]

    # Analytics answers only once every input checkpoint is confirmed, the engagement topic and the bootstrap included.
    wait_until(lambda: personal(viewer, first)["source"] == "ANALYTICS", "Analytics never served the personal list",
               seconds=240)
    progress = stack.sql("libra_recommendation", "SELECT source, completed_at IS NOT NULL FROM bootstrap_progress "
                         "WHERE generation = 1 ORDER BY source")
    require(sorted(progress) == [["CATALOG", "t"], ["ENGAGEMENT", "t"], ["PLAYBACK", "t"], ["PROFILES", "t"]],
            "The bootstrap did not complete every source, engagement included")
    passed("Analytics bootstrap completed all four sources against Core, the engagement replay included")

    def outbox(profile):
        return stack.sql("libra_core", "SELECT event_type, aggregate_version, published_at IS NOT NULL FROM outbox_events "
                         "WHERE topic = 'core.engagement.v1' AND aggregate_id = '{0}' ORDER BY aggregate_version", profile)

    def marks(profile):
        return stack.sql("libra_recommendation", "SELECT list, content_id, present, version FROM profile_title_marks "
                         "WHERE profile_id = '{0}' ORDER BY version", profile)

    movie = titles["free_movie"]
    for method in ("PUT", "PUT", "DELETE", "DELETE", "PUT"):
        viewer.core(method, f"/profiles/{first}/watchlist/{movie}", status=204)
    require([row[:2] for row in outbox(first)] == [["WatchlistItemAdded", "1"], ["WatchlistItemRemoved", "2"],
                                                    ["WatchlistItemAdded", "3"]],
            "Five watchlist requests must produce exactly the three real changes at versions 1-3")
    passed("Watchlist: PUT, PUT, DELETE, DELETE, PUT gave three events at versions 1, 2, 3; repeats emitted nothing")

    before = personal(viewer, first)
    require(before["source"] == "ANALYTICS" and before["items"], "The personal list must hold Analytics' titles")
    target = ids(before)[0]
    other_before = ids(personal(viewer, second))
    viewer.core("PUT", f"/profiles/{first}/hidden-titles/{target}", status=204)
    viewer.core("PUT", f"/profiles/{first}/hidden-titles/{target}", status=204)
    after = personal(viewer, first)
    require(target not in ids(after), "A hidden title must leave the list at once")
    v1, _ = viewer.core("GET", f"/profiles/{first}/recommendations?limit=100")
    require(target not in [item["id"] for item in v1["items"]], "A hidden title must leave the V1 list at once")
    require(other_before == ids(personal(viewer, second)),
            "Hiding on one profile must not change the other profile's list")
    hidden, _ = viewer.core("GET", f"/profiles/{first}/hidden-titles")
    require([entry["contentId"] for entry in hidden] == [target], "The hidden list must hold the hidden title")
    passed("Not interested: the hidden title left the personal and V1 lists in the next response; the other profile "
           "kept its list; a repeated hide emitted nothing")

    wait_until(lambda: marks(first) == [["WATCHLIST", movie, "t", "3"], ["HIDDEN", target, "t", "4"]],
               "Analytics never applied the watchlist and hide changes", seconds=120)
    require(all(row[2] == "t" for row in outbox(first)), "Core's publisher must have sent every engagement event")
    passed("Kafka: Analytics' projection holds WATCHLIST present at version 3 and HIDDEN present at version 4")

    viewer.core("DELETE", f"/profiles/{first}/hidden-titles/{target}", status=204)
    viewer.core("DELETE", f"/profiles/{first}/hidden-titles/{target}", status=204)
    wait_until(lambda: marks(first) == [["WATCHLIST", movie, "t", "3"], ["HIDDEN", target, "f", "5"]],
               "Analytics never applied the undo", seconds=120)
    wait_until(lambda: target in ids(personal(viewer, first)),
               "The title never came back after the undo", seconds=120)
    passed("Undo: one TitleUnhidden at version 5 reached Analytics and the title is recommended again")

    viewer.core("PUT", f"/profiles/{second}/hidden-titles/{titles['premium_movie']}", status=204)
    wait_until(lambda: marks(second) == [["HIDDEN", titles["premium_movie"], "t", "1"]],
               "Analytics never applied the second profile's hide", seconds=120)
    version = [p for p in viewer.core("GET", "/profiles")[0] if p["id"] == second][0]["version"]
    viewer.core("DELETE", f"/profiles/{second}?expectedVersion={version}", status=204)
    require(stack.sql("libra_core", "SELECT count(*) FROM hidden_titles WHERE profile_id = '{0}'", second) == [["0"]],
            "Core must remove a deleted profile's hidden titles")
    wait_until(lambda: marks(second) == [], "Analytics never erased the deleted profile's lists", seconds=120)
    passed("Profile deletion: Core cascaded the hidden list and Analytics' tombstone erased the profile's marks")

    received = stack.sql("libra_recommendation", "SELECT count(*) FROM processed_events WHERE topic = 'core.engagement.v1'")
    parked = stack.sql("libra_recommendation", "SELECT count(*) FROM dead_letters WHERE source_topic = 'core.engagement.v1'")
    require(int(received[0][0]) >= 6 and parked == [["0"]], "Engagement events must be received once each and none parked")
    passed(f"Receipts: {received[0][0]} engagement events processed, none parked")

    check_blend(stack, viewer, first, seed["contents"])  # Last: it stops Analytics.

    args.evidence.parent.mkdir(parents=True, exist_ok=True)
    evidence = {"result": "ANALYTICS_RA06_PASS", "runId": os.environ.get("LIBRA_RA03_RUN_ID") or None,
                "generatedAt": datetime.now(timezone.utc).isoformat(timespec="seconds"), "checks": CHECKS}
    args.evidence.write_text(json.dumps(evidence, indent=2) + "\n", encoding="utf-8")


if __name__ == "__main__":
    try:
        main()
    except Exception as failure:  # noqa: BLE001 - only our fixed messages may print
        print(f"FAIL: {failure if isinstance(failure, RuntimeError) else type(failure).__name__}", flush=True)
        raise SystemExit(1)
