package com.mflgameday.live.data

import com.mflgameday.live.model.GamePhase
import com.mflgameday.live.model.LeagueConfig
import com.mflgameday.live.model.LiveFieldSituation
import com.mflgameday.live.model.LiveFieldSituationResolver
import com.mflgameday.live.model.PlayKind
import kotlinx.coroutines.test.runTest
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MflAndEspnPipelineIntegrationTest {

  @Test
  fun mflLoginAndMyLeagues_extractsCookieAndMultiLeagueList() = runTest {
    val server = MockWebServer()
    server.enqueue(
      MockResponse()
        .setResponseCode(200)
        .addHeader("Set-Cookie", "MFL_USER_ID=aGVsbG9fdG9rZW4=; Path=/; HttpOnly")
        .setBody("""<?xml version="1.0" encoding="utf-8"?><status MFL_USER_ID="aGVsbG9fdG9rZW4=">OK</status>""")
    )
    // Single-league object vs multi-league array polymorphism test
    server.enqueue(
      MockResponse()
        .setResponseCode(200)
        .setBody(
          """
          {
            "leagues": {
              "league": [
                {
                  "league_id": "22539",
                  "name": "Beerfest",
                  "url": "https://www47.myfantasyleague.com/2026/home/22539",
                  "franchise_id": "0014",
                  "franchise_name": "Tampa Titans"
                },
                {
                  "league_id": "10479",
                  "name": "Wyoming Valley Conference",
                  "url": "https://www43.myfantasyleague.com/2026/home/10479",
                  "franchise_id": "0002",
                  "franchise_name": "Gridiron Kings"
                }
              ]
            }
          }
          """.trimIndent()
        )
    )
    server.start()
    try {
      val baseUrl = server.url("/").toString().trimEnd('/')
      val client = MflApiClient(apiBaseUrl = baseUrl, minRequestSpacingMs = 1L)

      val cookie = client.login("ceo_user", "secret_pw", year = 2026)
      assertEquals("aGVsbG9fdG9rZW4=", cookie)

      val leagues = client.fetchMyLeagues(cookie, year = 2026)
      assertEquals(2, leagues.size)
      assertEquals("22539", leagues[0].leagueId)
      assertEquals("0014", leagues[0].franchiseId)
      assertEquals("10479", leagues[1].leagueId)
    } finally {
      server.shutdown()
    }
  }

  @Test
  fun mflBestBallLeagueMetadataAndSingleMatchupLiveScoring_parseAccurately() = runTest {
    val server = MockWebServer()
    server.enqueue(
      MockResponse().setBody(
        """
        {
          "league": {
            "id": "22539",
            "name": "Beerfest",
            "baseURL": "https://www47.myfantasyleague.com",
            "bestLineup": "Yes",
            "precision": "0",
            "starters": {
              "count": "9",
              "position": { "name": "QB", "limit": "1-2" }
            },
            "franchises": {
              "franchise": { "id": "0014", "name": "Beerfest Champs", "abbrev": "BFC" }
            }
          }
        }
        """.trimIndent()
      )
    )
    server.enqueue(
      MockResponse().setBody(
        """
        {
          "liveScoring": {
            "matchup": {
              "franchise": [
                {
                  "id": "0014",
                  "score": "108",
                  "isHome": "1",
                  "playersCurrentlyPlaying": "5",
                  "playersYetToPlay": "2",
                  "gameSecondsRemaining": "15400",
                  "players": {
                    "player": {
                      "id": "14777",
                      "score": "24",
                      "status": "starter",
                      "gameSecondsRemaining": "1200"
                    }
                  }
                },
                {
                  "id": "0007",
                  "score": "95",
                  "isHome": "0",
                  "playersCurrentlyPlaying": "4",
                  "playersYetToPlay": "1"
                }
              ]
            }
          }
        }
        """.trimIndent()
      )
    )
    server.start()
    try {
      val base = server.url("/").toString().trimEnd('/')
      val client = MflApiClient(apiBaseUrl = base, minRequestSpacingMs = 1L)

      val meta = client.fetchLeagueMetadata("22539", 2026)
      assertTrue(meta.isBestBall)
      assertEquals(0, meta.precision)
      assertEquals(9, meta.starterCount)
      assertEquals("1-2", meta.positionLimits["QB"])
      assertEquals(1, meta.franchises.size)

      val cfg = LeagueConfig("22539", "Beerfest", 2026, "0014", "Beerfest Champs", baseUrl = base)
      val live = client.fetchLiveScoring(cfg, week = 11)
      assertEquals(1, live.size)
      assertEquals(2, live.first().franchises.size)
      assertEquals(108.0, live.first().franchises[0].score, 0.001)
      assertEquals(1, live.first().franchises[0].players.size)
    } finally {
      server.shutdown()
    }
  }

  @Test
  fun scoringBreakdownHtmlParser_decodesEntitiesAndLineBreaks() {
    val html = """
      <td class="points" id="points_14777"><a href="javascript:void(0);" title='&bull;4.00 pts for 1 Passing TDs &#xA;&bull;7.95 pts for 159&#xA; Passing Yards &#xA;&bull;-2.00 pts for 1 Interceptions &#xA;'>9.95</a></td>
      <td class="points" id="points_99999">-</td>
    """.trimIndent()

    val parsed = ScoringBreakdownParser.parse(html)
    val lines = parsed["14777"].orEmpty()
    assertEquals(3, lines.size)
    assertEquals("Passing TDs", lines[0].category)
    assertEquals("159", lines[1].count)
    assertEquals(7.95, lines[1].points, 0.001)
    assertEquals(-2.0, lines[2].points, 0.001)
    assertFalse(parsed.containsKey("99999"))
  }

  @Test
  fun espnScoreboardAndSummary_parsesSituationFieldProgressAndDeduplicatesDrives() = runTest {
    val server = MockWebServer()
    server.enqueue(
      MockResponse().setBody(
        """
        {
          "week": { "number": 11 },
          "events": [
            {
              "id": "401873072",
              "date": "2026-11-22T18:00Z",
              "shortName": "TB @ DET",
              "status": {
                "period": 3,
                "displayClock": "6:28",
                "type": { "name": "STATUS_IN_PROGRESS", "state": "in" }
              },
              "competitions": [
                {
                  "competitors": [
                    {
                      "id": "27",
                      "homeAway": "away",
                      "score": "21",
                      "team": { "id": "27", "abbreviation": "TB", "location": "Tampa Bay", "name": "Buccaneers" }
                    },
                    {
                      "id": "8",
                      "homeAway": "home",
                      "score": "17",
                      "team": { "id": "8", "abbreviation": "DET", "location": "Detroit", "name": "Lions" }
                    }
                  ],
                  "situation": {
                    "possession": "8",
                    "isRedZone": true,
                    "down": 2,
                    "downDistanceText": "2nd & Goal at TB 6",
                    "possessionText": "TB 6",
                    "yardLine": 6
                  }
                }
              ]
            }
          ]
        }
        """.trimIndent()
      )
    )
    server.enqueue(
      MockResponse().setBody(
        """
        {
          "header": { "id": "401873072", "competitions": [] },
          "scoringPlays": [
            { "id": "p2", "text": "Chris Godwin 94 Yd pass from Baker Mayfield (Chase McLaughlin Kick)" }
          ],
          "drives": {
            "previous": [
              {
                "plays": [
                  { "id": "p2", "sequenceNumber": "200", "type": { "text": "Passing Touchdown" }, "scoringPlay": true, "awayScore": 21, "homeScore": 17 },
                  { "id": "p1", "sequenceNumber": "100", "type": { "text": "Rush" }, "scoringPlay": false, "awayScore": 14, "homeScore": 17 }
                ]
              }
            ],
            "current": {
              "plays": [
                { "id": "p2", "sequenceNumber": "200", "type": { "text": "Passing Touchdown" }, "scoringPlay": true, "awayScore": 21, "homeScore": 17 }
              ]
            }
          }
        }
        """.trimIndent()
      )
    )
    server.start()
    try {
      val espn = EspnApiClient(baseUrl = server.url("/").toString().trimEnd('/'))
      val sb = espn.fetchScoreboard()
      assertEquals(1, sb.games.size)
      val g = sb.games.single()
      assertEquals(GamePhase.LIVE, g.phase)
      assertEquals("TBB", g.away.team.code)
      assertTrue(g.inRedZone)
      assertEquals("2nd & Goal at TB 6", g.downDistanceText)
      assertTrue((g.fieldProgressFraction ?: 0f) >= 0.90f)

      val summary = espn.fetchGameSummary("401873072")
      // Duplicate play `p2` across previous + current drive must be deduplicated and sorted after `p1`!
      assertEquals(2, summary.plays.size)
      assertEquals("p1", summary.plays[0].id)
      assertEquals("p2", summary.plays[1].id)
      assertEquals(PlayKind.TOUCHDOWN, summary.plays[1].kind)
      assertEquals("Chris Godwin 94 Yd pass from Baker Mayfield (Chase McLaughlin Kick)", summary.plays[1].text)
    } finally {
      server.shutdown()
    }
  }

  @Test
  fun mflStatus_parsesCompletedAndLineupWeek_andAdvancesEffectiveActiveWeekMidWeek() = runTest {
    val server = MockWebServer()
    // 1. Mid-week (Tue/Wed): CompletedWeek == LiveScoringWeek == 11, while CurrentWeek/UpcomingWeek/LineupWeek == 12
    server.enqueue(
      MockResponse().setBody(
        """
        {
          "version": "1.0",
          "encoding": "utf-8",
          "mfl_status": {
            "year": "2026",
            "weeks": {
              "LiveScoringWeek": "11",
              "CompletedWeek": "11",
              "CurrentWeek": "12",
              "UpcomingWeek": "12",
              "LineupWeek": "12"
            }
          }
        }
        """.trimIndent()
      )
    )
    // 2. Monday Night Football still active: CompletedWeek == 10, LiveScoringWeek == 11, UpcomingWeek == 12
    server.enqueue(
      MockResponse().setBody(
        """
        {
          "version": "1.0",
          "encoding": "utf-8",
          "mfl_status": {
            "year": "2026",
            "weeks": {
              "LiveScoringWeek": "11",
              "CompletedWeek": "10",
              "CurrentWeek": "11",
              "UpcomingWeek": "12",
              "LineupWeek": "12"
            }
          }
        }
        """.trimIndent()
      )
    )
    server.start()
    try {
      val client = MflApiClient(apiBaseUrl = server.url("/").toString().trimEnd('/'), minRequestSpacingMs = 1L)
      val midWeek = client.fetchStatus(2026)
      assertEquals(11, midWeek.completedWeek)
      assertEquals(11, midWeek.liveScoringWeek)
      assertEquals(12, midWeek.currentWeek)
      assertEquals("Must advance to Week 12 once Week 11 is marked CompletedWeek", 12, midWeek.effectiveActiveWeek)

      val activeMonday = client.fetchStatus(2026)
      assertEquals(10, activeMonday.completedWeek)
      assertEquals(11, activeMonday.liveScoringWeek)
      assertEquals("Must stay on Week 11 while Week 11 is not yet CompletedWeek", 11, activeMonday.effectiveActiveWeek)
    } finally {
      server.shutdown()
    }
  }

  @Test
  fun espnPostTouchdownOfficialTimeout_clearsStuckRedZoneAndSpotsKickoffTee() = runTest {
    val server = MockWebServer()
    // Simulates ESPN's exact mid-commercial-break payload after TD + XP + "Official Timeout"
    // where ESPN still leaves isRedZone = true, down = -1, yardLine = 15!
    server.enqueue(
      MockResponse().setBody(
        """
        {
          "week": { "number": 12 },
          "events": [
            {
              "id": "401873999",
              "date": "2026-11-26T17:30Z",
              "status": {
                "period": 2,
                "displayClock": "4:12",
                "type": { "name": "STATUS_IN_PROGRESS", "state": "in" }
              },
              "competitions": [
                {
                  "competitors": [
                    {
                      "id": "6",
                      "homeAway": "away",
                      "score": "14",
                      "team": { "id": "6", "abbreviation": "DAL", "location": "Dallas", "name": "Cowboys" }
                    },
                    {
                      "id": "8",
                      "homeAway": "home",
                      "score": "21",
                      "team": { "id": "8", "abbreviation": "DET", "location": "Detroit", "name": "Lions" }
                    }
                  ],
                  "situation": {
                    "possession": "8",
                    "isRedZone": true,
                    "down": -1,
                    "downDistanceText": "",
                    "possessionText": "DAL 15",
                    "yardLine": 15,
                    "lastPlay": {
                      "text": "Official Timeout",
                      "type": { "text": "Official Timeout" }
                    }
                  }
                }
              ]
            }
          ]
        }
        """.trimIndent()
      )
    )
    server.enqueue(
      MockResponse().setBody(
        """
        {
          "header": { "id": "401873999" },
          "scoringPlays": [
            { "id": "p50", "text": "Jahmyr Gibbs 8 Yd Run (Jake Bates Kick)" }
          ],
          "drives": {
            "current": {
              "plays": [
                {
                  "id": "p50",
                  "sequenceNumber": "500",
                  "type": { "text": "Rushing Touchdown" },
                  "text": "J.Gibbs right tackle for 8 yards, TOUCHDOWN.",
                  "scoringPlay": true,
                  "awayScore": 14,
                  "homeScore": 21
                },
                {
                  "id": "p51",
                  "sequenceNumber": "510",
                  "type": { "text": "Official Timeout" },
                  "text": "Official Timeout at 04:12.",
                  "scoringPlay": false,
                  "awayScore": 14,
                  "homeScore": 21
                }
              ]
            }
          }
        }
        """.trimIndent()
      )
    )
    server.start()
    try {
      val espn = EspnApiClient(baseUrl = server.url("/").toString().trimEnd('/'))
      val sb = espn.fetchScoreboard()
      val summary = espn.fetchGameSummary("401873999")
      val refined = LiveFieldSituationResolver.refineWithPlayHistory(sb.games.single(), summary.plays)
      assertEquals(LiveFieldSituation.KICKOFF_PENDING, refined.fieldSituation)
      assertFalse("Refined game must clear ESPN's stuck PAT Red Zone flag", refined.effectiveInRedZone)
      assertEquals("8", refined.possessionEspnId)
      assertEquals(0.35f, refined.fieldProgressFraction ?: 0f, 0.001f)
    } finally {
      server.shutdown()
    }
  }

  @Test
  fun espnDefensiveStripSackFumbleRecoveryTouchdown_classifiesAsTouchdownNotOtherScore() = runTest {
    val server = MockWebServer()
    server.enqueue(
      MockResponse().setBody(
        """
        {
          "header": { "id": "401873083" },
          "scoringPlays": [
            {
              "id": "401873083512",
              "type": { "id": "80", "text": "Sack Opp Fumble Recovery", "abbreviation": "SFOP" },
              "text": "T.J. Watt Fumble Recovery in End Zone (Chris Boswell Kick)",
              "awayScore": 0,
              "homeScore": 7,
              "scoringType": { "name": "touchdown", "displayName": "Touchdown", "abbreviation": "TD" }
            }
          ],
          "drives": {
            "previous": [
              {
                "plays": [
                  {
                    "id": "401873083512",
                    "sequenceNumber": "51200",
                    "type": { "id": "80", "text": "Sack Opp Fumble Recovery" },
                    "text": "(Shotgun) B.Nix sacked at DEN 6 for -13 yards. FUMBLES, RECOVERED by PIT-T.Watt at DEN -3. TOUCHDOWN. C.Boswell extra point is GOOD, Center-C.Kuntz, Holder-C.Johnston.",
                    "scoringPlay": true,
                    "isTurnover": true,
                    "statYardage": 0,
                    "awayScore": 0,
                    "homeScore": 7,
                    "period": { "number": 1 },
                    "clock": { "displayValue": "6:03" },
                    "start": { "team": { "id": "7" } },
                    "wallclock": "2026-11-27T20:22:33Z"
                  },
                  {
                    "id": "401873083901",
                    "sequenceNumber": "51300",
                    "type": { "id": "5", "text": "Rush" },
                    "text": "J.Warren left tackle for 12 yards, TOUCHDOWN NULLIFIED by Penalty.",
                    "scoringPlay": false,
                    "awayScore": 0,
                    "homeScore": 7
                  },
                  {
                    "id": "401873083902",
                    "sequenceNumber": "51400",
                    "type": { "id": "24", "text": "Pass Reception" },
                    "text": "B.Nix pass deep right to C.Sutton for 30 yards, TOUCHDOWN. The Replay Official reviewed the runner broke the plane ruling, and the play was REVERSED. B.Nix pass deep right to C.Sutton to PIT 1 for 29 yards.",
                    "scoringPlay": false,
                    "awayScore": 0,
                    "homeScore": 7
                  },
                  {
                    "id": "401873083903",
                    "sequenceNumber": "51500",
                    "type": { "id": "79", "text": "Defensive 2pt Conversion" },
                    "text": "M.Fitzpatrick defensive two-point conversion.",
                    "scoringPlay": true,
                    "awayScore": 0,
                    "homeScore": 9
                  }
                ]
              }
            ]
          }
        }
        """.trimIndent()
      )
    )
    server.start()
    try {
      val espn = EspnApiClient(baseUrl = server.url("/").toString().trimEnd('/'))
      val summary = espn.fetchGameSummary("401873083")
      assertEquals(4, summary.plays.size)

      val wattTd = summary.plays[0]
      assertEquals("401873083512", wattTd.id)
      assertEquals(PlayKind.TOUCHDOWN, wattTd.kind)
      assertTrue(wattTd.isTurnover)
      assertEquals("7", wattTd.offenseTeamId)

      assertFalse(summary.plays[1].kind == PlayKind.TOUCHDOWN)
      assertFalse(summary.plays[2].kind == PlayKind.TOUCHDOWN)
      assertEquals(PlayKind.OTHER_SCORE, summary.plays[3].kind)
    } finally {
      server.shutdown()
    }
  }

  @Test
  fun mflNormalizeFranchiseId_stripsCommissionerZeroZeroZeroZeroWhenOwnedFranchisePresent() {
    assertEquals("0007", MflApiClient.normalizeFranchiseId("0000,0007"))
    assertEquals("0002", MflApiClient.normalizeFranchiseId("0002, 0000"))
    assertEquals("0006", MflApiClient.normalizeFranchiseId("0006"))
    assertEquals(null, MflApiClient.normalizeFranchiseId("0000"))
    assertEquals(null, MflApiClient.normalizeFranchiseId(null))
  }

  @Test
  fun mflLiveStatsBreakdownCalculator_computesExactBenchPlayerAndTeamDefenseBreakdowns() {
    val ajaxHtml = """
      <script type="text/javascript">
      var xmlBaseURL = 'https://www43.myfantasyleague.com/fflnetdynamic2026/';
      var ls_nfl_games = [];
      ls_nfl_games["BUF"] = [];
      ls_nfl_games["BUF"].opp = "KCC";
      ls_nfl_games["DEN"] = [];
      ls_nfl_games["DEN"].opp = "PIT";
      ls_nfl_games["PIT"] = [];
      ls_nfl_games["PIT"].opp = "DEN";
      ls_nfl_games["LAR"] = [];
      ls_nfl_games["LAR"].opp = "GBP";
      var ls_cat_desc = {
        '#P' : "Passing TDs",
        'PY' : "Passing Yards",
        '#C' : "Receiving TDs",
        'CC' : "Completions",
        'CY' : "Receiving Yards",
        'RY' : "Rushing Yards",
        'FG' : "yd Field Goal",
        'IC' : "Interceptions",
        'FC' : "Fumble Recoveries (from Opponent)",
        'SK' : "Sacked a QB",
        'TPA' : "Total Points Allowed",
        'DIF' : "Point Differential"
      };
      var ls_list_cats = {
        'FR' : 1,
        'FG' : 1
      };
      var ls_team_pos = { QB:0,RB:0,WR:0,PK:0,TE:0,Def:1 };
      var ls_uses_idps = 0;
      ls_player["13595"] = new LSPlayer("13595","Rudolph, Mason", "QB", "PIT", "QB");
      ls_player["14102"] = new LSPlayer("14102","Metcalf, DK", "WR", "PIT", "WR");
      ls_player["15111"] = new LSPlayer("15111","Boswell, Chris", "PK", "PIT", "PK");
      ls_player["0504"] = new LSPlayer("0504","Bills", "Def", "BUF", "Def");
      ls_player["0528"] = new LSPlayer("0528","Rams", "Def", "LAR", "Def");

      function score_player(pid,ppos) {
        var points = 0;
        var val = undefined;
        if(/QB|RB|WR|PK/.test(ppos)) {
           if(ls_stats[pid] != undefined) {
              val = ls_stats[pid]["#P"];
              points += ls_get_points("#P", val, "0", "10", "*4", "");
              val = ls_stats[pid]["PY"];
              points += ls_get_points("PY", val, "0", "999", "*0.05", "");
              val = ls_stats[pid]["CC"];
              points += ls_get_points("CC", val, "0", "99", "*1", "");
              val = ls_stats[pid]["#C"];
              points += ls_get_points("#C", val, "0", "10", "*6", "");
              val = ls_stats[pid]["CY"];
              points += ls_get_points("CY", val, "0", "999", "*0.1", "");
              val = ls_stats[pid]["RY"];
              points += ls_get_points("RY", val, "0", "999", "1/25", "");
              if (ls_stats[pid]["FG"] !== undefined) {
                 var vals = ls_stats[pid]["FG"].split(",");
                 for(var i in vals) {
                    val = vals[i];
              points += ls_get_points("FG", val, "0", "39", "3", "");
              points += ls_get_points("FG", val, "40", "49", "4", "");
              points += ls_get_points("FG", val, "50", "59", "5", "");
                 }
              }
          }
        }
        if(ppos == "Def") {
           var opp = ls_nfl_games[pid].opp;
           if(ls_tstats[pid] != undefined) {
              val = ls_tstats[pid]["TPA"];
              if(val == undefined) { val = "0"; }
              points += ls_get_points("TPA", val, "0", "1", "10", "");
              points += ls_get_points("TPA", val, "2", "6", "7", "");
              points += ls_get_points("TPA", val, "7", "13", "4", "");
              val = ls_tstats[pid]["SK"];
              if(val == undefined) { val = "0"; }
              points += ls_get_points("SK", val, "0", "25", "*1", "");
              val = ls_tstats[pid]["DIF"];
              if(val == undefined) { val = "0"; }
              points += ls_get_points("DIF", val, "1", "99", "6", "");
          }
        }
        show_math[pid] = pid_str;
        return(points);
      }
      function score_player_proj(pid,ppos) {
        return 999;
      }
      </script>
    """.trimIndent()

    val liveStatsTxt = "DATE|1795818455|Fri Nov 27, 2026\n" +
      "REFRESH|40\n" +
      "13595|#P 1\r|PY 104\r|RY 30\r|FL 0\n" +
      "14102|#C 1\r|CC 3\r|CY 36\n" +
      "15111|FG 47\r,33\r\n" +
      "BUF|DIF 3|SK 1|TPA 10\n"

    val rules = MflLiveStatsBreakdownCalculator.parseAjaxLeagueRules(ajaxHtml)
    val stats = MflLiveStatsBreakdownCalculator.parseLiveWeekStats(liveStatsTxt)

    assertEquals("https://www43.myfantasyleague.com/fflnetdynamic2026/", rules.xmlBaseUrl)
    assertFalse(rules.usesIdps)
    assertTrue("Def" in rules.teamPositions)

    // Mason Rudolph (bench QB): 1 Pass TD (4.00) + 104 Pass Yds (5.20) + 30 Rush Yds int-div 1/25 (1.00)
    val rudolph = MflLiveStatsBreakdownCalculator.computeBreakdownsForPlayer(
      playerId = "13595",
      rawScore = RawMflPlayerScore("13595", score = 10.20, isStarter = false, gameSecondsRemaining = 895),
      fallbackPlayer = null,
      rules = rules,
      liveStats = stats
    )
    assertEquals(3, rudolph.size)
    assertEquals("Passing TDs", rudolph[0].category)
    assertEquals("1", rudolph[0].count)
    assertEquals(4.0, rudolph[0].points, 0.001)
    assertEquals("Passing Yards", rudolph[1].category)
    assertEquals("104", rudolph[1].count)
    assertEquals(5.20, rudolph[1].points, 0.001)
    assertEquals("Rushing Yards", rudolph[2].category)
    assertEquals("30", rudolph[2].count)
    assertEquals(1.0, rudolph[2].points, 0.001)

    // DK Metcalf (bench WR): 3 Completions (3.00) + 1 Rec TD (6.00) + 36 Rec Yds (3.60) = 12.60
    val metcalf = MflLiveStatsBreakdownCalculator.computeBreakdownsForPlayer(
      playerId = "14102",
      rawScore = RawMflPlayerScore("14102", score = 12.60, isStarter = false, gameSecondsRemaining = 895),
      fallbackPlayer = null,
      rules = rules,
      liveStats = stats
    )
    assertEquals(12.60, metcalf.sumOf { it.points }, 0.001)

    // Kicker multi-FG comma list with CRLF inside list (`47\r,33`)
    val boswell = MflLiveStatsBreakdownCalculator.computeBreakdownsForPlayer(
      playerId = "15111",
      rawScore = RawMflPlayerScore("15111", score = 7.0, isStarter = false, gameSecondsRemaining = 895),
      fallbackPlayer = null,
      rules = rules,
      liveStats = stats
    )
    assertEquals(2, boswell.size)
    assertEquals("47", boswell[0].count)
    assertEquals(4.0, boswell[0].points, 0.001)
    assertEquals("33", boswell[1].count)
    assertEquals(3.0, boswell[1].points, 0.001)

    // Buffalo Defense: TPA 10 (4.0) + SK 1 (1.0) + DIF 3 (6.0) = 11.0
    val bills = MflLiveStatsBreakdownCalculator.computeBreakdownsForPlayer(
      playerId = "0504",
      rawScore = RawMflPlayerScore("0504", score = 11.0, isStarter = true, gameSecondsRemaining = 0),
      fallbackPlayer = null,
      rules = rules,
      liveStats = stats
    )
    assertEquals(3, bills.size)
    assertEquals(11.0, bills.sumOf { it.points }, 0.001)

    // Scheduled Def Guard: game not started (3600s left, score 0, missing from tstats) -> MUST NOT fabricate TPA=0 (10 pts)
    val rams = MflLiveStatsBreakdownCalculator.computeBreakdownsForPlayer(
      playerId = "0528",
      rawScore = RawMflPlayerScore("0528", score = 0.0, isStarter = false, gameSecondsRemaining = 3600),
      fallbackPlayer = null,
      rules = rules,
      liveStats = stats
    )
    assertTrue("Scheduled team defense must not emit pre-kickoff TPA points", rams.isEmpty())
  }

  @Test
  fun mflFetchScoringBreakdowns_hydratesMissingBenchPlayersViaAjaxLsAndLiveStatsWithRefererAndCache() = runTest {
    val server = MockWebServer()
    server.start()
    try {
      val baseUrl = server.url("/").toString().trimEnd('/')
      val client = MflApiClient(apiBaseUrl = baseUrl, minRequestSpacingMs = 1L)
      val config = LeagueConfig(
        leagueId = "10479",
        leagueName = "Wyoming Valley Conference",
        year = 2026,
        franchiseId = "0008",
        franchiseName = "Cleaveland Steamers",
        baseUrl = baseUrl
      )

      val ajaxRulesBody = """
        <script type="text/javascript">
        var xmlBaseURL = '$baseUrl/fflnetdynamic2026/';
        var ls_cat_desc = { '#P' : "Passing TDs", 'PY' : "Passing Yards" };
        var ls_list_cats = {};
        var ls_team_pos = { QB:0,Def:1 };
        var ls_uses_idps = 0;
        ls_player["13595"] = new LSPlayer("13595","Rudolph, Mason", "QB", "PIT", "QB");
        function score_player(pid,ppos) {
          var points = 0;
          var val = undefined;
          if(/QB|RB|WR|PK/.test(ppos)) {
            if(ls_stats[pid] != undefined) {
              val = ls_stats[pid]["#P"];
              points += ls_get_points("#P", val, "0", "10", "*4", "");
              val = ls_stats[pid]["PY"];
              points += ls_get_points("PY", val, "0", "999", "*0.05", "");
            }
          }
          show_math[pid] = pid_str;
          return(points);
        }
        </script>
      """.trimIndent()

      // Call 1: summary (starter 0504 only) -> ajax_ls -> live_stats_12.txt (hydrated bench 13595)
      server.enqueue(
        MockResponse().setBody(
          """<td class="points" id="points_0504"><a title='&bull;6.00 pts for 3 Point Differential &bull;4.00 pts for 10 Total Points Allowed &bull;1.00 pts for 1 Sacked a QB'>11.00</a></td>"""
        )
      )
      server.enqueue(MockResponse().setBody(ajaxRulesBody))
      server.enqueue(MockResponse().setBody("DATE|1795818455|Now\n13595|#P 1|PY 104\n"))

      // Call 2 (same week, short window): summary still omits 13595 -> ajax_ls & live_stats_12.txt MUST hit cache!
      server.enqueue(
        MockResponse().setBody(
          """<td class="points" id="points_0504"><a title='&bull;6.00 pts for 3 Point Differential &bull;4.00 pts for 10 Total Points Allowed &bull;1.00 pts for 1 Sacked a QB'>11.00</a></td>"""
        )
      )

      val rawMatchups = listOf(
        RawMflMatchup(
          franchises = listOf(
            RawMflFranchiseLive(
              franchiseId = "0010",
              score = 89.80,
              isHome = true,
              playersCurrentlyPlaying = 2,
              playersYetToPlay = 3,
              gameSecondsRemaining = 1790,
              players = listOf(
                RawMflPlayerScore("0504", score = 11.00, isStarter = true, gameSecondsRemaining = 0),
                RawMflPlayerScore("13595", score = 9.20, isStarter = false, gameSecondsRemaining = 895),
                RawMflPlayerScore("99999", score = 0.0, isStarter = false, gameSecondsRemaining = 3600)
              )
            )
          )
        )
      )

      val firstMap = client.fetchScoringBreakdowns(config, week = 12, rawMatchups = rawMatchups)
      assertEquals(3, firstMap["0504"].orEmpty().size)
      val rudolphLines = firstMap["13595"].orEmpty()
      assertEquals(2, rudolphLines.size)
      assertEquals(4.0, rudolphLines[0].points, 0.001)
      assertEquals(5.2, rudolphLines[1].points, 0.001)
      assertEquals(9.20, rudolphLines.sumOf { it.points }, 0.001)

      val reqSummary = server.takeRequest()
      val reqAjax = server.takeRequest()
      val reqStats = server.takeRequest()
      assertTrue(reqSummary.path.orEmpty().contains("/2026/live_scoring_summary"))
      assertTrue(reqAjax.path.orEmpty().contains("/2026/ajax_ls?L=10479&W=12"))
      assertTrue(reqStats.path.orEmpty().contains("/fflnetdynamic2026/live_stats_12.txt"))
      assertEquals("$baseUrl/2026/ajax_ls?L=10479&W=12", reqStats.getHeader("Referer"))

      // Second call within liveStats TTL reuses both cached ajax_ls rules and cached live_stats_12.txt!
      val secondMap = client.fetchScoringBreakdowns(config, week = 12, rawMatchups = rawMatchups)
      assertEquals(4, server.requestCount)
      assertEquals(9.20, secondMap["13595"].orEmpty().sumOf { it.points }, 0.001)

      // Third call: second league sharing the same live_stats cache observes a newer TD score (15.20 vs cached 9.20)
      val leagueB = config.copy(leagueId = "10480", leagueName = "Second League")
      val updatedMatchups = listOf(
        RawMflMatchup(
          franchises = listOf(
            RawMflFranchiseLive(
              franchiseId = "0010",
              score = 95.80,
              isHome = true,
              playersCurrentlyPlaying = 2,
              playersYetToPlay = 3,
              gameSecondsRemaining = 800,
              players = listOf(
                RawMflPlayerScore("13595", score = 15.20, isStarter = false, gameSecondsRemaining = 800)
              )
            )
          )
        )
      )
      server.enqueue(MockResponse().setBody("")) // leagueB summary omits bench
      server.enqueue(MockResponse().setBody(ajaxRulesBody)) // leagueB ajax_ls
      val lagRes = client.fetchScoringBreakdownsWithStatus(leagueB, week = 12, rawMatchups = updatedMatchups)
      assertTrue(
        "Cached live_stats lagging leagueB's score must mark incomplete so coordinator retries",
        lagRes.hasIncompleteBenchHydration
      )
    } finally {
      server.shutdown()
    }
  }

  @Test
  fun mflFetchScoringBreakdownsWithStatus_marksIncompleteBenchHydrationOnTransientAjaxFailure() = runTest {
    val server = MockWebServer()
    server.start()
    try {
      val baseUrl = server.url("/").toString().trimEnd('/')
      val client = MflApiClient(apiBaseUrl = baseUrl, minRequestSpacingMs = 1L)
      val config = LeagueConfig(
        leagueId = "10479",
        leagueName = "Wyoming Valley Conference",
        year = 2026,
        franchiseId = "0008",
        franchiseName = "Cleaveland Steamers",
        baseUrl = baseUrl
      )
      val rawMatchups = listOf(
        RawMflMatchup(
          franchises = listOf(
            RawMflFranchiseLive(
              franchiseId = "0010",
              score = 20.20,
              isHome = true,
              playersCurrentlyPlaying = 1,
              playersYetToPlay = 0,
              gameSecondsRemaining = 895,
              players = listOf(
                RawMflPlayerScore("0504", score = 11.00, isStarter = true, gameSecondsRemaining = 0),
                RawMflPlayerScore("13595", score = 9.20, isStarter = false, gameSecondsRemaining = 895)
              )
            )
          )
        )
      )

      // Summary succeeds with starter 0504, while ajax_ls returns HTTP 500 on both retry attempts
      server.enqueue(
        MockResponse().setBody(
          """<td class="points" id="points_0504"><a title='&bull;4.00 pts for 10 Total Points Allowed'>4.00</a></td>"""
        )
      )
      server.enqueue(MockResponse().setResponseCode(500).setBody("upstream error"))
      server.enqueue(MockResponse().setResponseCode(500).setBody("upstream error"))

      val res = client.fetchScoringBreakdownsWithStatus(config, week = 12, rawMatchups = rawMatchups)
      assertTrue("Must flag incomplete hydration so coordinator retries next poll", res.hasIncompleteBenchHydration)
      assertEquals(1, res.breakdowns["0504"].orEmpty().size)
      assertTrue(res.breakdowns["13595"].isNullOrEmpty())
    } finally {
      server.shutdown()
    }
  }

  @Test
  fun mflReconcileLiveScoring_fixesBeerfestStalePlayerTotalsAndBestBallOptimalStarters() = runTest {
    val server = MockWebServer()
    server.start()
    try {
      val baseUrl = server.url("/").toString().trimEnd('/')
      val client = MflApiClient(apiBaseUrl = baseUrl, minRequestSpacingMs = 1L)
      val config = LeagueConfig(
        leagueId = "22539",
        leagueName = "Beerfest",
        year = 2026,
        franchiseId = "0014",
        franchiseName = "Short Bus All-Stars",
        baseUrl = baseUrl,
        isBestBall = true,
        precision = 0,
        starterCount = 9,
        positionLimits = mapOf(
          "QB" to "1-2",
          "RB" to "2-4",
          "WR" to "2-4",
          "TE" to "1-3",
          "Def" to "1"
        )
      )

      val playersDb = mapOf(
        "17030" to com.mflgameday.live.model.FantasyPlayer("17030", "Ward, Cam", "QB", com.mflgameday.live.model.NflTeam("TEN")),
        "16583" to com.mflgameday.live.model.FantasyPlayer("16583", "Penix Jr., Michael", "QB", com.mflgameday.live.model.NflTeam("ATL")),
        "16593" to com.mflgameday.live.model.FantasyPlayer("16593", "Corum, Blake", "RB", com.mflgameday.live.model.NflTeam("LAR")),
        "15253" to com.mflgameday.live.model.FantasyPlayer("15253", "Etienne, Travis", "RB", com.mflgameday.live.model.NflTeam("NOS")),
        "15972" to com.mflgameday.live.model.FantasyPlayer("15972", "Mason, Jordan", "RB", com.mflgameday.live.model.NflTeam("MIN")),
        "15789" to com.mflgameday.live.model.FantasyPlayer("15789", "Watson, Christian", "WR", com.mflgameday.live.model.NflTeam("GBP")),
        "15751" to com.mflgameday.live.model.FantasyPlayer("15751", "London, Drake", "WR", com.mflgameday.live.model.NflTeam("ATL")),
        "17070" to com.mflgameday.live.model.FantasyPlayer("17070", "Burden, Luther", "WR", com.mflgameday.live.model.NflTeam("CHI")),
        "14127" to com.mflgameday.live.model.FantasyPlayer("14127", "Meyers, Jakobi", "WR", com.mflgameday.live.model.NflTeam("JAC")),
        "17498" to com.mflgameday.live.model.FantasyPlayer("17498", "Tyson, Jordyn", "WR", com.mflgameday.live.model.NflTeam("NOS")),
        "15889" to com.mflgameday.live.model.FantasyPlayer("15889", "Okonkwo, Chigoziem", "TE", com.mflgameday.live.model.NflTeam("WAS")),
        "0501" to com.mflgameday.live.model.FantasyPlayer("0501", "Bills, Buffalo", "Def", com.mflgameday.live.model.NflTeam("BUF"))
      )

      // Stale export?TYPE=liveScoring: Drake London stuck at 6 (instead of 11), Cam Ward dropped to 0 on bench
      // while Michael Penix (4) is marked starter, and Jordyn Tyson stuck at 5 on bench (actually 7 > Meyers 6)!
      val staleRawMatchups = listOf(
        RawMflMatchup(
          franchises = listOf(
            RawMflFranchiseLive(
              franchiseId = "0014",
              score = 74.0,
              isHome = true,
              playersCurrentlyPlaying = 4,
              playersYetToPlay = 1,
              gameSecondsRemaining = 9000,
              players = listOf(
                RawMflPlayerScore("16583", score = 4.0, isStarter = true, gameSecondsRemaining = 1800),
                RawMflPlayerScore("17030", score = 0.0, isStarter = false, gameSecondsRemaining = 1800),
                RawMflPlayerScore("16593", score = 28.0, isStarter = true, gameSecondsRemaining = 0),
                RawMflPlayerScore("15253", score = 5.0, isStarter = true, gameSecondsRemaining = 1800),
                RawMflPlayerScore("15972", score = 1.0, isStarter = false, gameSecondsRemaining = 1800),
                RawMflPlayerScore("15789", score = 16.0, isStarter = true, gameSecondsRemaining = 0),
                RawMflPlayerScore("15751", score = 6.0, isStarter = true, gameSecondsRemaining = 1800),
                RawMflPlayerScore("17070", score = 7.0, isStarter = true, gameSecondsRemaining = 0),
                RawMflPlayerScore("14127", score = 6.0, isStarter = true, gameSecondsRemaining = 1800),
                RawMflPlayerScore("17498", score = 5.0, isStarter = false, gameSecondsRemaining = 1800),
                RawMflPlayerScore("15889", score = 0.0, isStarter = true, gameSecondsRemaining = 3600),
                RawMflPlayerScore("0501", score = 8.0, isStarter = true, gameSecondsRemaining = 0)
              )
            )
          )
        )
      )

      val summaryHtml = """
        <td class="points" id="points_15751"><a title='&bull;7 pts for 72 Receiving Yards &#xA;&bull;4 pts for 4 Receptions &#xA;'>11</a></td>
        <td class="points" id="points_17070"><a title='&bull;4 pts for 44 Receiving Yards &#xA;&bull;3 pts for 3 Receptions &#xA;'>7</a></td>
        <td class="points" id="points_14127"><a title='&bull;3 pts for 36 Receiving Yards &#xA;&bull;3 pts for 3 Receptions &#xA;'>6</a></td>
      """.trimIndent()

      val ajaxHtml = """
        <script type="text/javascript">
        var xmlBaseURL = '$baseUrl/fflnetdynamic2026/';
        var precision = 0;
        var ls_best_lineup = 1;
        var ls_num_starters = 9;
        var ls_nfl_games = [];
        ls_nfl_games["ATL"] = []; ls_nfl_games["ATL"].opp = "MIN"; ls_nfl_games["ATL"].time = 1795975200;
        ls_nfl_games["TEN"] = []; ls_nfl_games["TEN"].opp = "JAC"; ls_nfl_games["TEN"].time = 1795975200;
        ls_nfl_games["JAC"] = []; ls_nfl_games["JAC"].opp = "TEN"; ls_nfl_games["JAC"].time = 1795975200;
        ls_nfl_games["LAR"] = []; ls_nfl_games["LAR"].opp = "GBP"; ls_nfl_games["LAR"].time = 1795654800;
        ls_nfl_games["GBP"] = []; ls_nfl_games["GBP"].opp = "LAR"; ls_nfl_games["GBP"].time = 1795654800;
        ls_nfl_games["NOS"] = []; ls_nfl_games["NOS"].opp = "CIN"; ls_nfl_games["NOS"].time = 1795975200;
        ls_nfl_games["MIN"] = []; ls_nfl_games["MIN"].opp = "ATL"; ls_nfl_games["MIN"].time = 1795975200;
        ls_nfl_games["CHI"] = []; ls_nfl_games["CHI"].opp = "DET"; ls_nfl_games["CHI"].time = 1795716000;
        ls_nfl_games["WAS"] = []; ls_nfl_games["WAS"].opp = "ARI"; ls_nfl_games["WAS"].time = 1795987500;
        ls_nfl_games["BUF"] = []; ls_nfl_games["BUF"].opp = "KCC"; ls_nfl_games["BUF"].time = 1795742400;
        var ls_cat_desc = {
          'PY' : "Passing Yards", 'RY' : "Rushing Yards", '#R' : "Rushing TDs",
          'CY' : "Receiving Yards", 'CC' : "Receptions", '#C' : "Receiving TDs",
          'IN' : "Interceptions", 'TPA' : "Total Points Allowed", 'SK' : "Sacked a QB", 'DIF' : "Point Differential"
        };
        var ls_list_cats = {};
        var ls_team_pos = { QB:0,RB:0,WR:0,TE:0,Def:1 };
        var ls_uses_idps = 0;
        ls_player["16583"] = new LSPlayer("16583","Penix Jr., Michael", "QB", "ATL", "QB");
        ls_player["17030"] = new LSPlayer("17030","Ward, Cam", "QB", "TEN", "QB");
        ls_player["16593"] = new LSPlayer("16593","Corum, Blake", "RB", "LAR", "RB");
        ls_player["15253"] = new LSPlayer("15253","Etienne, Travis", "RB", "NOS", "RB");
        ls_player["15972"] = new LSPlayer("15972","Mason, Jordan", "RB", "MIN", "RB");
        ls_player["15789"] = new LSPlayer("15789","Watson, Christian", "WR", "GBP", "WR");
        ls_player["15751"] = new LSPlayer("15751","London, Drake", "WR", "ATL", "WR");
        ls_player["17070"] = new LSPlayer("17070","Burden, Luther", "WR", "CHI", "WR");
        ls_player["14127"] = new LSPlayer("14127","Meyers, Jakobi", "WR", "JAC", "WR");
        ls_player["17498"] = new LSPlayer("17498","Tyson, Jordyn", "WR", "NOS", "WR");
        ls_player["15889"] = new LSPlayer("15889","Okonkwo, Chigoziem", "TE", "WAS", "TE");
        ls_player["0501"] = new LSPlayer("0501","Bills", "Def", "BUF", "Def");
        function score_player(pid,ppos) {
          var points = 0;
          var val = undefined;
          if(ppos == "Def") {
            if(ls_tstats[pid] != undefined) {
              val = ls_tstats[pid]["DIF"]; if(val == undefined) { val = "0"; }
              points += ls_get_points("DIF", val, "1", "99", "3", "");
              val = ls_tstats[pid]["SK"]; if(val == undefined) { val = "0"; }
              points += ls_get_points("SK", val, "0", "25", "*1", "");
              val = ls_tstats[pid]["TPA"]; if(val == undefined) { val = "0"; }
              points += ls_get_points("TPA", val, "7", "13", "4", "");
            }
          }
          if(/QB|RB|WR|TE/.test(ppos)) {
            if(ls_stats[pid] != undefined) {
              val = ls_stats[pid]["PY"]; points += ls_get_points("PY", val, "-50", "999", "1/20", "");
              val = ls_stats[pid]["RY"]; points += ls_get_points("RY", val, "-50", "999", "1/10", "");
              val = ls_stats[pid]["#R"]; points += ls_get_points("#R", val, "0", "10", "*6", "");
              val = ls_stats[pid]["CY"]; points += ls_get_points("CY", val, "-50", "999", "1/10", "");
              val = ls_stats[pid]["CC"]; points += ls_get_points("CC", val, "0", "99", "*1", "");
              val = ls_stats[pid]["#C"]; points += ls_get_points("#C", val, "0", "10", "*6", "");
              val = ls_stats[pid]["IN"]; points += ls_get_points("IN", val, "0", "99", "*-1", "");
            }
          }
          return(points);
        }
        </script>
      """.trimIndent()

      val liveStatsTxt = """
        DATE|1795980852|Sun Nov 29, 2026 2:34pm ET
        ATL|QUARTER H|REMAINING 0:00|DIF -7|TPA 14
        TEN|QUARTER H|REMAINING 0:00|DIF -18|TPA 28
        JAC|QUARTER H|REMAINING 0:00|DIF 18|TPA 10
        LAR|QUARTER F|REMAINING 0:00|DIF 10|TPA 17
        GBP|QUARTER F|REMAINING 0:00|DIF -10|TPA 27
        NOS|QUARTER H|REMAINING 0:00|DIF -3|TPA 17
        MIN|QUARTER H|REMAINING 0:00|DIF 7|TPA 7
        CHI|QUARTER F|REMAINING 0:00|DIF 3|TPA 20
        BUF|QUARTER F|REMAINING 0:00|DIF 3|SK 1|TPA 10
        16583|PY 116|IN 1
        17030|PY 94|RY 35|#R 1
        16593|RY 184|#R 1|CY 21|CC 2
        15253|CY 18|CC 4
        15972|RY 18
        15789|CY 65|CC 4|#C 1
        15751|CY 72|CC 4
        17070|CY 44|CC 3
        14127|CY 36|CC 3
        17498|CY 48|CC 3
      """.trimIndent()

      server.enqueue(MockResponse().setBody(summaryHtml))
      server.enqueue(MockResponse().setBody(ajaxHtml))
      server.enqueue(MockResponse().setBody(liveStatsTxt))

      val res = client.fetchScoringBreakdownsWithStatus(
        config = config,
        week = 12,
        rawMatchups = staleRawMatchups,
        playersDb = playersDb
      )

      val snap = com.mflgameday.live.engine.BestBallAndPaceCalculator.buildLeagueSnapshot(
        config = config,
        week = 12,
        franchisesMap = mapOf("0014" to com.mflgameday.live.model.FranchiseInfo("0014", "Short Bus All-Stars", "SBAS")),
        rawMatchups = res.reconciledMatchups.ifEmpty { staleRawMatchups },
        playersDb = playersDb,
        projections = emptyMap(),
        breakdowns = res.breakdowns,
        previousSnapshot = null,
        nowMillis = 1_000L
      )
      val side = snap.matchups.single().franchises.first { it.franchiseId == "0014" }

      // Drake London MUST be 11 (7 + 4), NOT 6 ("Raw 11.00 -> Rounded = 6")!
      val london = side.starters.first { it.playerId == "15751" }
      assertEquals(11.0, london.score, 0.001)
      assertEquals(11.0, london.breakdowns.sumOf { it.points }, 0.001)
      val londonAudit = com.mflgameday.live.model.ScoringBreakdownFormatter.auditPlayer(london, precision = 0)
      assertFalse("Drake London 7 + 4 = 11 must have zero rounding delta", londonAudit.hasRoundingOrBonusDelta)

      // Optimal 9 starters must promote Cam Ward (13 > Penix 4) and Jordyn Tyson (7 > Meyers 6)!
      val starterIds = side.starters.map { it.playerId }.toSet()
      assertEquals(9, starterIds.size)
      assertTrue("Cam Ward (13) must replace Michael Penix (4) in Best Ball starters", "17030" in starterIds)
      assertFalse("Michael Penix (4) must move to bench", "16583" in starterIds)
      assertTrue("Jordyn Tyson (7) must replace Jakobi Meyers (6) in Best Ball starters", "17498" in starterIds)
      assertFalse("Jakobi Meyers (6) must move to bench", "14127" in starterIds)

      // Reconciled team total: Ward(13) + Corum(28) + Etienne(5) + Watson(16) + London(11) + Burden(7) + Tyson(7) + Okonkwo(0) + Bills(8) = 95!
      assertEquals(95.0, side.score, 0.001)
      assertEquals(side.starters.sumOf { it.score }, side.score, 0.001)
    } finally {
      server.shutdown()
    }
  }

  @Test
  fun mflReconcileLiveScoring_fixesWvcTrevorLawrenceLagAndJaguarsDefenseMidGameZeroDropAcrossDoubleheaders() = runTest {
    val server = MockWebServer()
    server.start()
    try {
      val baseUrl = server.url("/").toString().trimEnd('/')
      val client = MflApiClient(apiBaseUrl = baseUrl, minRequestSpacingMs = 1L)
      val config = LeagueConfig(
        leagueId = "10479",
        leagueName = "Wyoming Valley Conference",
        year = 2026,
        franchiseId = "0002",
        franchiseName = "The Meth Lab All-Stars",
        baseUrl = baseUrl,
        isBestBall = false,
        precision = 2,
        starterCount = 9
      )
      val playersDb = mapOf(
        "15237" to com.mflgameday.live.model.FantasyPlayer("15237", "Lawrence, Trevor", "QB", com.mflgameday.live.model.NflTeam("JAC")),
        "0509" to com.mflgameday.live.model.FantasyPlayer("0509", "Jaguars, Jacksonville", "Def", com.mflgameday.live.model.NflTeam("JAC")),
        "16161" to com.mflgameday.live.model.FantasyPlayer("16161", "Robinson, Bijan", "RB", com.mflgameday.live.model.NflTeam("ATL"))
      )

      // Doubleheader: Franchise 0002 plays BOTH 0007 and 0004.
      // export?TYPE=liveScoring lags Trevor Lawrence at 8.35 (missing Rushing TD +6.20) AND zero-drops Jaguars Def (0509) to 0.00!
      fun buildRawSide0002() = RawMflFranchiseLive(
        franchiseId = "0002",
        score = 24.95, // 8.35 + 0.00 + 16.60 (missing 6.20 + 12.00 = 18.20 -> real total is 43.15!)
        isHome = false,
        playersCurrentlyPlaying = 2,
        playersYetToPlay = 0,
        gameSecondsRemaining = 3600,
        players = listOf(
          RawMflPlayerScore("15237", score = 8.35, isStarter = true, gameSecondsRemaining = 1800),
          RawMflPlayerScore("0509", score = 0.00, isStarter = true, gameSecondsRemaining = 0),
          RawMflPlayerScore("16161", score = 16.60, isStarter = true, gameSecondsRemaining = 1800)
        )
      )
      val rawDoubleheader = listOf(
        RawMflMatchup(listOf(buildRawSide0002(), RawMflFranchiseLive("0007", 50.0, true, 1, 0, 1800, emptyList()))),
        RawMflMatchup(listOf(buildRawSide0002(), RawMflFranchiseLive("0004", 37.55, true, 1, 0, 1800, emptyList())))
      )

      val summaryHtml = """
        <td class="points" id="points_15237"><a title='&bull;6.00 pts for 1 Rushing TDs &#xA;&bull;8.35 pts for 167 Passing Yards &#xA;&bull;0.20 pts for 2 Rushing Yards &#xA;'>14.55</a></td>
        <td class="points" id="points_0509"><a title='&bull;6.00 pts for 18 Point Differential &#xA;&bull;4.00 pts for 10 Total Points Allowed &#xA;&bull;2.00 pts for 2 Sacked a QB &#xA;'>12.00</a></td>
        <td class="points" id="points_16161"><a title='&bull;6.00 pts for 1 Rushing TDs &#xA;&bull;1.00 pts for 1 Receptions &#xA;&bull;7.30 pts for 73 Rushing Yards &#xA;&bull;2.30 pts for 23 Receiving Yards &#xA;'>16.60</a></td>
      """.trimIndent()

      val ajaxHtml = """
        <script type="text/javascript">
        var xmlBaseURL = '$baseUrl/fflnetdynamic2026/';
        var precision = 2;
        var ls_best_lineup = 0;
        var ls_nfl_games = [];
        ls_nfl_games["JAC"] = []; ls_nfl_games["JAC"].opp = "TEN"; ls_nfl_games["JAC"].time = 1795975200;
        ls_nfl_games["ATL"] = []; ls_nfl_games["ATL"].opp = "MIN"; ls_nfl_games["ATL"].time = 1795975200;
        var ls_cat_desc = {
          'PY' : "Passing Yards", 'RY' : "Rushing Yards", '#R' : "Rushing TDs",
          'CY' : "Receiving Yards", 'CC' : "Receptions",
          'TPA' : "Total Points Allowed", 'SK' : "Sacked a QB", 'DIF' : "Point Differential"
        };
        var ls_list_cats = {};
        var ls_team_pos = { QB:0,RB:0,WR:0,TE:0,Def:1 };
        var ls_uses_idps = 0;
        ls_player["15237"] = new LSPlayer("15237","Lawrence, Trevor", "QB", "JAC", "QB");
        ls_player["16161"] = new LSPlayer("16161","Robinson, Bijan", "RB", "ATL", "RB");
        ls_player["0509"] = new LSPlayer("0509","Jaguars", "Def", "JAC", "Def");
        function score_player(pid,ppos) {
          var points = 0;
          var val = undefined;
          if(ppos == "Def") {
            if(ls_tstats[pid] != undefined) {
              val = ls_tstats[pid]["DIF"]; if(val == undefined) { val = "0"; }
              points += ls_get_points("DIF", val, "1", "99", "6", "");
              val = ls_tstats[pid]["SK"]; if(val == undefined) { val = "0"; }
              points += ls_get_points("SK", val, "0", "25", "*1", "");
              val = ls_tstats[pid]["TPA"]; if(val == undefined) { val = "0"; }
              points += ls_get_points("TPA", val, "7", "13", "4", "");
            }
          }
          if(/QB|RB/.test(ppos)) {
            if(ls_stats[pid] != undefined) {
              val = ls_stats[pid]["PY"]; points += ls_get_points("PY", val, "0", "999", "*0.05", "");
              val = ls_stats[pid]["RY"]; points += ls_get_points("RY", val, "0", "999", "*0.1", "");
              val = ls_stats[pid]["#R"]; points += ls_get_points("#R", val, "0", "10", "*6", "");
              val = ls_stats[pid]["CY"]; points += ls_get_points("CY", val, "0", "999", "*0.1", "");
              val = ls_stats[pid]["CC"]; points += ls_get_points("CC", val, "0", "99", "*1", "");
            }
          }
          return(points);
        }
        </script>
      """.trimIndent()

      val fullLiveStats = """
        DATE|1795980853|Sun Nov 29, 2026 2:34pm ET
        JAC|QUARTER H|REMAINING 0:00|DIF 18|SK 2|TPA 10
        ATL|QUARTER H|REMAINING 0:00|DIF -7|TPA 14
        15237|PY 167|RY 2|#R 1
        16161|RY 73|#R 1|CY 23|CC 1
      """.trimIndent()

      server.enqueue(MockResponse().setBody(summaryHtml))
      server.enqueue(MockResponse().setBody(ajaxHtml))
      server.enqueue(MockResponse().setBody(fullLiveStats))

      val poll1 = client.fetchScoringBreakdownsWithStatus(
        config = config,
        week = 12,
        rawMatchups = rawDoubleheader,
        playersDb = playersDb
      )
      assertEquals(2, poll1.reconciledMatchups.size)
      for (m in poll1.reconciledMatchups) {
        val f0002 = m.franchises.first { it.franchiseId == "0002" }
        assertEquals(43.15, f0002.score, 0.001)
        val tlaw = f0002.players.first { it.playerId == "15237" }
        val jags = f0002.players.first { it.playerId == "0509" }
        assertEquals(14.55, tlaw.score, 0.001)
        assertEquals(12.00, jags.score, 0.001)
        assertEquals("Halftime defense must keep 1800s remaining instead of zero-drop 0s", 1800, jags.gameSecondsRemaining)
      }

      // Poll 2: Simulate MFL's non-atomic file rewrite where `JAC` & `15237` momentarily vanish from `live_stats_12.txt`
      // — anti-zero-drop guard must preserve `JAC` & `15237` stats!
      val partialRewriteLiveStats = """
        DATE|1795980895|Sun Nov 29, 2026 2:35pm ET
        ATL|QUARTER H|REMAINING 0:00|DIF -7|TPA 14
        16161|RY 73|#R 1|CY 23|CC 1
      """.trimIndent()
      val mergedStats = MflLiveStatsBreakdownCalculator.mergePreservingActiveGames(
        previous = MflLiveStatsBreakdownCalculator.parseLiveWeekStats(fullLiveStats),
        fresh = MflLiveStatsBreakdownCalculator.parseLiveWeekStats(partialRewriteLiveStats),
        rules = MflLiveStatsBreakdownCalculator.parseAjaxLeagueRules(ajaxHtml)
      )
      assertTrue("JAC team stats must survive transient mid-write omission", "JAC" in mergedStats.teamStats)
      assertTrue("Trevor Lawrence 15237 player stats must survive transient mid-write omission", "15237" in mergedStats.playerStats)
    } finally {
      server.shutdown()
    }
  }

  @Test
  fun mflReconcileLiveScoring_handlesDownwardCachedStatsDropAndSummaryOnlyFranchiseAdjustment() {
    val config = LeagueConfig(
      leagueId = "10479",
      leagueName = "Wyoming Valley Conference",
      year = 2026,
      franchiseId = "0001",
      franchiseName = "Home Squad",
      baseUrl = "https://www43.myfantasyleague.com",
      isBestBall = false,
      precision = 2
    )
    val ajaxRules = MflLiveStatsBreakdownCalculator.parseAjaxLeagueRules(
      """
      <script type="text/javascript">
      var precision = 2;
      var ls_cat_desc = { 'PY' : "Passing Yards", 'IN' : "Interceptions" };
      ls_player["15237"] = new LSPlayer("15237","Lawrence, Trevor", "QB", "JAC", "QB");
      function score_player(pid,ppos) {
        var points = 0;
        var val = undefined;
        if(/QB/.test(ppos) && ls_stats[pid] != undefined) {
          val = ls_stats[pid]["PY"]; points += ls_get_points("PY", val, "0", "999", "*0.05", "");
          val = ls_stats[pid]["IN"]; points += ls_get_points("IN", val, "0", "99", "*-2", "");
        }
        return(points);
      }
      </script>
      """.trimIndent()
    )
    // Cached live_stats before interception: 200 PY = 10.00 pts
    val staleCachedStats = MflLiveStatsBreakdownCalculator.parseLiveWeekStats("DATE|1795980800|Now\n15237|PY 200\n")
    // Fresh export + fresh summary after interception: 10.00 - 2.00 = 8.00 pts
    val postIntMatchups = listOf(
      RawMflMatchup(
        franchises = listOf(
          RawMflFranchiseLive(
            franchiseId = "0001",
            score = 11.00, // 8.00 starter + 3.00 HFA
            isHome = true,
            playersCurrentlyPlaying = 1,
            playersYetToPlay = 0,
            gameSecondsRemaining = 1200,
            players = listOf(
              RawMflPlayerScore("15237", score = 8.00, isStarter = true, gameSecondsRemaining = 1200)
            )
          )
        )
      )
    )
    val postIntSummary = ScoringBreakdownParser.parseWithScores(
      """<td class="points" id="points_15237"><a title='&bull;10.00 pts for 200 Passing Yards &#xA;&bull;-2.00 pts for 1 Interceptions &#xA;'>8.00</a></td>"""
    )
    val downwardCached = MflLiveStatsBreakdownCalculator.reconcileLiveMatchups(
      config = config,
      rawMatchups = postIntMatchups,
      playersDb = emptyMap(),
      summaryParsed = postIntSummary,
      rules = ajaxRules,
      liveStats = staleCachedStats,
      usedCachedLiveStats = true
    )
    assertTrue("Downward score drop must flag cached live_stats as stale", downwardCached.hasLaggingCachedStats)
    assertEquals(
      "Must keep fresh post-INT 8.00 score instead of overwriting with stale cached 10.00",
      8.00,
      downwardCached.matchups[0].franchises[0].players[0].score,
      0.001
    )
    assertEquals(2, downwardCached.breakdowns["15237"].orEmpty().size)

    // Summary-only reconciliation (rules == null) must preserve +3.00 HFA adjustment when starter updates 10 -> 14 (team 13 -> 17)
    val preTdWithHfa = listOf(
      RawMflMatchup(
        franchises = listOf(
          RawMflFranchiseLive(
            franchiseId = "0001",
            score = 13.00, // 10.00 starter + 3.00 HFA
            isHome = true,
            playersCurrentlyPlaying = 1,
            playersYetToPlay = 0,
            gameSecondsRemaining = 900,
            players = listOf(
              RawMflPlayerScore("15237", score = 10.00, isStarter = true, gameSecondsRemaining = 900)
            )
          )
        )
      )
    )
    val updatedSummary = ScoringBreakdownParser.parseWithScores(
      """<td class="points" id="points_15237"><a title='&bull;10.00 pts for 200 Passing Yards &#xA;&bull;4.00 pts for 1 Passing TDs &#xA;'>14.00</a></td>"""
    )
    val summaryOnly = MflLiveStatsBreakdownCalculator.reconcileLiveMatchups(
      config = config,
      rawMatchups = preTdWithHfa,
      playersDb = emptyMap(),
      summaryParsed = updatedSummary,
      rules = null,
      liveStats = null
    )
    assertEquals(14.00, summaryOnly.matchups[0].franchises[0].players[0].score, 0.001)
    assertEquals(
      "Summary-only reconciliation must preserve +3.00 HFA adjustment (14.00 + 3.00 = 17.00)",
      17.00,
      summaryOnly.matchups[0].franchises[0].score,
      0.001
    )
  }
}
