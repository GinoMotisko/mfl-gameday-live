package com.mflgameday.live.engine

import com.mflgameday.live.data.RawMflFranchiseLive
import com.mflgameday.live.data.RawMflMatchup
import com.mflgameday.live.data.RawMflPlayerScore
import com.mflgameday.live.model.FantasyPlayer
import com.mflgameday.live.model.FranchiseInfo
import com.mflgameday.live.model.LeagueConfig
import com.mflgameday.live.model.NflTeam
import com.mflgameday.live.model.ScoringBreakdownLine
import com.mflgameday.live.ui.screens.BestBallTagKind
import com.mflgameday.live.ui.screens.displayWinProbabilityPercents
import com.mflgameday.live.ui.screens.formatBestBallContendersHeader
import com.mflgameday.live.ui.screens.formatBestBallPlayerTag
import com.mflgameday.live.ui.screens.formatLineupRemainingClockBadge
import com.mflgameday.live.ui.screens.formatMatchupSideProgressLine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BestBallWinProbabilityTest {

  private val beerfestConfig = LeagueConfig(
    leagueId = "22539",
    leagueName = "Beerfest",
    year = 2026,
    franchiseId = "0014",
    franchiseName = "Short Bus All-Stars",
    baseUrl = "https://www47.myfantasyleague.com",
    isBestBall = true,
    precision = 0,
    starterCount = 9,
    positionLimits = linkedMapOf(
      "QB" to "1-2",
      "RB" to "2-4",
      "WR" to "2-4",
      "TE" to "1-3",
      "Def" to "1"
    )
  )

  private val beerfestPlayersDb = mapOf(
    // Short Bus All-Stars (0014)
    "15889" to FantasyPlayer("15889", "Okonkwo, Chigoziem", "TE", NflTeam("WAS")),
    "17030" to FantasyPlayer("17030", "Ward, Cam", "QB", NflTeam("TEN")),
    "0515" to FantasyPlayer("0515", "Seahawks, Seattle", "Def", NflTeam("SEA")),
    "15253" to FantasyPlayer("15253", "Etienne, Travis", "RB", NflTeam("NOS")),
    "15972" to FantasyPlayer("15972", "Mason, Jordan", "RB", NflTeam("MIN")),
    "16593" to FantasyPlayer("16593", "Corum, Blake", "RB", NflTeam("LAR")),
    "17498" to FantasyPlayer("17498", "Tyson, Jordyn", "WR", NflTeam("NOS")),
    "15789" to FantasyPlayer("15789", "Watson, Christian", "WR", NflTeam("GBP")),
    "17052" to FantasyPlayer("17052", "Tuten, Bhayshul", "RB", NflTeam("JAC")),
    "0501" to FantasyPlayer("0501", "Bills, Buffalo", "Def", NflTeam("BUF")),
    "17031" to FantasyPlayer("17031", "Sanders, Shedeur", "QB", NflTeam("CLE")),
    "17070" to FantasyPlayer("17070", "Burden, Luther", "WR", NflTeam("CHI")),
    "14127" to FantasyPlayer("14127", "Meyers, Jakobi", "WR", NflTeam("JAC")),
    "15751" to FantasyPlayer("15751", "London, Drake", "WR", NflTeam("ATL")),
    "17599" to FantasyPlayer("17599", "Douglas, Caleb", "WR", NflTeam("MIA")),
    // Big Pimpin (0003)
    "17511" to FantasyPlayer("17511", "Fields, Malachi", "WR", NflTeam("NYG")),
    "13592" to FantasyPlayer("13592", "Darnold, Sam", "QB", NflTeam("SEA")),
    "12626" to FantasyPlayer("12626", "Henry, Derrick", "RB", NflTeam("BAL")),
    "16174" to FantasyPlayer("16174", "Rodriguez, Chris", "RB", NflTeam("JAC")),
    "0524" to FantasyPlayer("0524", "Vikings, Minnesota", "Def", NflTeam("MIN")),
    "14833" to FantasyPlayer("14833", "Jeudy, Jerry", "WR", NflTeam("CLE")),
    "17482" to FantasyPlayer("17482", "Washington Jr., Mike", "RB", NflTeam("LVR")),
    "13299" to FantasyPlayer("13299", "Kittle, George", "TE", NflTeam("SFO")),
    "16582" to FantasyPlayer("16582", "Nix, Bo", "QB", NflTeam("DEN")),
    "12186" to FantasyPlayer("12186", "Diggs, Stefon", "WR", NflTeam("WAS")),
    "11244" to FantasyPlayer("11244", "Kelce, Travis", "TE", NflTeam("KCC")),
    "15284" to FantasyPlayer("15284", "Waddle, Jaylen", "WR", NflTeam("DEN")),
    "0506" to FantasyPlayer("0506", "Bengals, Cincinnati", "Def", NflTeam("CIN")),
    "13130" to FantasyPlayer("13130", "McCaffrey, Christian", "RB", NflTeam("SFO")),
    "16615" to FantasyPlayer("16615", "Nabers, Malik", "WR", NflTeam("NYG"))
  )

  private val beerfestProjections = mapOf(
    "15889" to 7.0, "17030" to 23.0, "0515" to 6.0, "15253" to 14.0, "15972" to 10.0,
    "16593" to 14.0, "17498" to 10.0, "15789" to 13.0, "17052" to 13.0, "0501" to 5.0,
    "17031" to 21.0, "17070" to 14.0, "14127" to 12.0, "15751" to 15.0, "17599" to 11.0,
    "17511" to 8.0, "13592" to 19.0, "12626" to 16.0, "16174" to 5.0, "0524" to 9.0,
    "14833" to 8.0, "17482" to 4.0, "13299" to 13.0, "16582" to 21.0, "12186" to 13.0,
    "11244" to 12.0, "15284" to 11.0, "0506" to 4.0, "13130" to 20.0, "16615" to 14.0
  )

  private fun buildBeerfestWeek14RawMatchup(): RawMflMatchup {
    val shortBus = RawMflFranchiseLive(
      franchiseId = "0014",
      score = 144.0,
      isHome = false,
      // MFL's raw liveScoring reports 0/0/0 at the franchise level once 9 starters are Final!
      playersCurrentlyPlaying = 0,
      playersYetToPlay = 0,
      gameSecondsRemaining = 0,
      players = listOf(
        RawMflPlayerScore("15889", 4.0, true, 0),
        RawMflPlayerScore("17030", 23.0, true, 0),
        RawMflPlayerScore("0515", 20.0, true, 0),
        RawMflPlayerScore("15253", 14.0, true, 0),
        RawMflPlayerScore("15972", 10.0, false, 0),
        RawMflPlayerScore("16593", 11.0, true, 0),
        RawMflPlayerScore("17498", 11.0, false, 0),
        RawMflPlayerScore("15789", 0.0, false, 3385), // Live SNF WR (Proj 13)
        RawMflPlayerScore("17052", 0.0, false, 3600), // Upcoming MNF RB Tuten (Proj 13)
        RawMflPlayerScore("0501", 7.0, false, 3385),  // Live SNF Bills Def (Proj 5)
        RawMflPlayerScore("17031", 17.0, true, 0),
        RawMflPlayerScore("17070", 17.0, true, 0),
        RawMflPlayerScore("14127", 0.0, false, 3600), // Upcoming MNF WR Meyers (Proj 12)
        RawMflPlayerScore("15751", 26.0, true, 0),
        RawMflPlayerScore("17599", 12.0, true, 0)
      )
    )

    val bigPimpin = RawMflFranchiseLive(
      franchiseId = "0003",
      score = 151.0,
      isHome = true,
      playersCurrentlyPlaying = 0,
      playersYetToPlay = 0,
      gameSecondsRemaining = 0,
      players = listOf(
        RawMflPlayerScore("17511", 0.0, false, 0),
        RawMflPlayerScore("13592", 36.0, true, 0),
        RawMflPlayerScore("12626", 8.0, true, 0),
        RawMflPlayerScore("16174", 0.0, false, 3600), // Upcoming MNF RB Rodriguez (Proj 5)
        RawMflPlayerScore("0524", 14.0, false, 0),
        RawMflPlayerScore("14833", 4.0, false, 0),
        RawMflPlayerScore("17482", 5.0, false, 0),
        RawMflPlayerScore("13299", 11.0, true, 0),
        RawMflPlayerScore("16582", 21.0, true, 0),
        RawMflPlayerScore("12186", 8.0, false, 0),
        RawMflPlayerScore("11244", 24.0, true, 0),
        RawMflPlayerScore("15284", 9.0, true, 0),
        RawMflPlayerScore("0506", 17.0, true, 0),
        RawMflPlayerScore("13130", 12.0, true, 0),
        RawMflPlayerScore("16615", 13.0, true, 0)
      )
    )
    return RawMflMatchup(franchises = listOf(shortBus, bigPimpin))
  }

  @Test
  fun beerfestWeek14ExactRegression_shortBus144VsBigPimpin151_modelsChasersBubbleAndWinProb() {
    val franchises = mapOf(
      "0014" to FranchiseInfo("0014", "Short Bus All-Stars", "SBAS"),
      "0003" to FranchiseInfo("0003", "Big Pimpin", "BIGP")
    )
    val snap = BestBallAndPaceCalculator.buildLeagueSnapshot(
      config = beerfestConfig,
      week = 14,
      franchisesMap = franchises,
      rawMatchups = listOf(buildBeerfestWeek14RawMatchup()),
      playersDb = beerfestPlayersDb,
      projections = beerfestProjections,
      breakdowns = emptyMap(),
      previousSnapshot = null,
      nowMillis = 1_700_000_000_000L
    )

    val matchup = snap.matchups.single()
    val shortBus = matchup.mySide("0014")!!
    val bigPimpin = matchup.opponentSide("0014")!!

    // 1. Win probability & Est must account for Best-of-N bench chasers (Watson, Tuten, Meyers, Bills Def)
    assertTrue(
      "Short Bus All-Stars (144 + 4 chasers vs 151) must be ~50-65% favorite, never 0%: got ${shortBus.winProbability}",
      shortBus.winProbability in 0.48f..0.68f
    )
    assertTrue(
      "Best Ball Monte Carlo expected score must exceed 151 (got ${shortBus.projectedScore})",
      shortBus.projectedScore >= 151.5
    )
    val (myWinPct, oppWinPct) = displayWinProbabilityPercents(shortBus.winProbability)
    assertTrue(myWinPct in 48..68)
    assertEquals(100, myWinPct + oppWinPct)

    // 2. Remaining clock & chaser counts reflect live SNF + upcoming MNF roster contenders
    assertEquals(2, shortBus.benchChasersPlaying)
    assertEquals(2, shortBus.benchChasersYetToPlay)
    assertEquals(3, shortBus.primeChasersCount)
    assertEquals(1, shortBus.longshotChasersCount)
    assertEquals(3385 + 3385 + 3600 + 3600, shortBus.gameSecondsRemaining)

    assertEquals(0, bigPimpin.benchChasersPlaying)
    assertEquals(1, bigPimpin.benchChasersYetToPlay)
    assertEquals(3600, bigPimpin.gameSecondsRemaining)

    // 3. Position-legal BUBBLE tags: Corum (11, RB2) and Douglas (12, FLEX) are bubble; Okonkwo (4, only TE) is NOT!
    val corum = shortBus.starters.first { it.playerId == "16593" }
    val douglas = shortBus.starters.first { it.playerId == "17599" }
    val okonkwo = shortBus.starters.first { it.playerId == "15889" }
    val seahawks = shortBus.starters.first { it.playerId == "0515" }

    assertTrue("Blake Corum (11) is displaced by RB Tuten", corum.isOptimalBubble)
    assertEquals("RB2", corum.bubbleSlotLabel)
    assertEquals("BUBBLE · RB2" to BestBallTagKind.BUBBLE, formatBestBallPlayerTag(corum, "%.0f"))

    assertTrue("Caleb Douglas (12) is displaced by WRs Watson/Meyers", douglas.isOptimalBubble)
    assertEquals("FLEX", douglas.bubbleSlotLabel)
    assertEquals("BUBBLE · FLEX" to BestBallTagKind.BUBBLE, formatBestBallPlayerTag(douglas, "%.0f"))

    assertFalse("Chigoziem Okonkwo (4) is required TE min=1 and cannot be displaced", okonkwo.isOptimalBubble)
    assertNull(formatBestBallPlayerTag(okonkwo, "%.0f"))
    assertFalse("Seattle Def (20) must not be falsely tagged as prime bubble", seahawks.isOptimalBubble)

    // 4. Per-contender CHASING > X / NEEDS > X thresholds & bench top-sorting
    val tuten = shortBus.bench.first { it.playerId == "17052" }
    val watson = shortBus.bench.first { it.playerId == "15789" }
    val meyers = shortBus.bench.first { it.playerId == "14127" }
    val bills = shortBus.bench.first { it.playerId == "0501" }

    assertEquals(11.0, tuten.optimalTargetThreshold!!, 0.001)
    assertTrue(tuten.canCrackOptimal)
    assertEquals("CHASING > 11" to BestBallTagKind.PRIME_CHASER, formatBestBallPlayerTag(tuten, "%.0f"))

    assertEquals(12.0, watson.optimalTargetThreshold!!, 0.001)
    assertTrue(watson.canCrackOptimal)
    assertEquals("CHASING > 12" to BestBallTagKind.PRIME_CHASER, formatBestBallPlayerTag(watson, "%.0f"))

    assertEquals(12.0, meyers.optimalTargetThreshold!!, 0.001)
    assertTrue(meyers.canCrackOptimal)
    assertEquals("CHASING > 12" to BestBallTagKind.PRIME_CHASER, formatBestBallPlayerTag(meyers, "%.0f"))

    assertEquals(20.0, bills.optimalTargetThreshold!!, 0.001)
    assertFalse(bills.canCrackOptimal)
    assertEquals("NEEDS > 20" to BestBallTagKind.LONGSHOT_CHASER, formatBestBallPlayerTag(bills, "%.0f"))

    // Active chasers sort ahead of finished bench players (Jordan Mason 10, Jordyn Tyson 11)
    val topFourBenchIds = shortBus.bench.take(4).map { it.playerId }.toSet()
    assertEquals(setOf("17052", "15789", "14127", "0501"), topFourBenchIds)

    // 5. Honest Best Ball UI progress copy
    assertEquals("2 live · 2 yet chasing · 9 set", formatMatchupSideProgressLine(shortBus, isBestBall = true))
    assertEquals("0 live · 1 yet chasing · 9 set", formatMatchupSideProgressLine(bigPimpin, isBestBall = true))
    assertEquals("4 chasing · 232m left", formatLineupRemainingClockBadge(shortBus, isBestBall = true))
    assertEquals("Roster Contenders (6 · 3 Prime Chasers, 1 Longshot)", formatBestBallContendersHeader(shortBus))

    // 6. Deterministic seed produces zero poll-to-poll jitter
    val snapRepeat = BestBallAndPaceCalculator.buildLeagueSnapshot(
      config = beerfestConfig,
      week = 14,
      franchisesMap = franchises,
      rawMatchups = listOf(buildBeerfestWeek14RawMatchup()),
      playersDb = beerfestPlayersDb,
      projections = beerfestProjections,
      breakdowns = emptyMap(),
      previousSnapshot = snap,
      nowMillis = 1_700_000_015_000L
    )
    assertEquals(shortBus.winProbability, snapRepeat.matchups.single().mySide("0014")!!.winProbability, 0.0f)
    assertEquals(shortBus.projectedScore, snapRepeat.matchups.single().mySide("0014")!!.projectedScore, 0.0)
  }

  @Test
  fun longshotComebackWithPendingChaser_neverDisplaysZeroPercentUntilFinal() {
    // Trailing by 46 points (105 vs 151) with 1 active MNF WR remaining (Tuten/Meyers):
    // even when 0/400 random draws score +47, UI must clamp to >= 1% until that MNF game goes Final!
    val raw = RawMflMatchup(
      franchises = listOf(
        RawMflFranchiseLive(
          franchiseId = "0014",
          score = 105.0,
          isHome = false,
          playersCurrentlyPlaying = 0,
          playersYetToPlay = 0,
          gameSecondsRemaining = 0,
          players = listOf(
            RawMflPlayerScore("17030", 20.0, true, 0),
            RawMflPlayerScore("17031", 10.0, true, 0),
            RawMflPlayerScore("15253", 12.0, true, 0),
            RawMflPlayerScore("16593", 11.0, true, 0),
            RawMflPlayerScore("15751", 15.0, true, 0),
            RawMflPlayerScore("17070", 13.0, true, 0),
            RawMflPlayerScore("17599", 10.0, true, 0),
            RawMflPlayerScore("15889", 4.0, true, 0),
            RawMflPlayerScore("0515", 10.0, true, 0),
            RawMflPlayerScore("14127", 0.0, false, 3600) // 1 active MNF WR chaser left (Proj 12)
          )
        ),
        RawMflFranchiseLive(
          franchiseId = "0003",
          score = 151.0,
          isHome = true,
          playersCurrentlyPlaying = 0,
          playersYetToPlay = 0,
          gameSecondsRemaining = 0,
          players = listOf(
            RawMflPlayerScore("13592", 36.0, true, 0),
            RawMflPlayerScore("16582", 21.0, true, 0),
            RawMflPlayerScore("13130", 12.0, true, 0),
            RawMflPlayerScore("12626", 8.0, true, 0),
            RawMflPlayerScore("16615", 13.0, true, 0),
            RawMflPlayerScore("15284", 9.0, true, 0),
            RawMflPlayerScore("11244", 24.0, true, 0),
            RawMflPlayerScore("13299", 11.0, true, 0),
            RawMflPlayerScore("0506", 17.0, true, 0)
          )
        )
      )
    )

    val snap = BestBallAndPaceCalculator.buildLeagueSnapshot(
      config = beerfestConfig,
      week = 14,
      franchisesMap = emptyMap(),
      rawMatchups = listOf(raw),
      playersDb = beerfestPlayersDb,
      projections = beerfestProjections,
      breakdowns = emptyMap(),
      previousSnapshot = null,
      nowMillis = 1_000L
    )
    val trailing = snap.matchups.single().mySide("0014")!!
    val (winPct, oppPct) = displayWinProbabilityPercents(trailing.winProbability)
    assertTrue("Pending chaser must keep winProbability > 0f", trailing.winProbability >= 0.01f)
    assertEquals("UI must display at least 1% Win while an active chaser remains", 1, winPct)
    assertEquals(99, oppPct)
  }

  @Test
  fun trailingTeamWithOnlyDeadIrOrFaBench_andAllGamesFinal_resolvesExactZeroAndHundred() {
    val playersWithIrAndFa = beerfestPlayersDb + mapOf(
      "99901" to FantasyPlayer("99901", "Injured Scratch", "WR", NflTeam("JAC")),
      "99902" to FantasyPlayer("99902", "Unsigned FreeAgent", "RB", NflTeam("FA"))
    )
    // Trailing team (144) has 0 active projected players left (only 0.0-projected IR scratch & FA with rem=3600),
    // while leading team (151 locked Final starters) still has Rodriguez on MNF: trailing team is truly eliminated (0%)!
    val eliminatedRaw = RawMflMatchup(
      franchises = listOf(
        RawMflFranchiseLive(
          franchiseId = "0014",
          score = 144.0,
          isHome = false,
          playersCurrentlyPlaying = 0,
          playersYetToPlay = 0,
          gameSecondsRemaining = 0,
          players = listOf(
            RawMflPlayerScore("15889", 4.0, true, 0),
            RawMflPlayerScore("17030", 23.0, true, 0),
            RawMflPlayerScore("0515", 20.0, true, 0),
            RawMflPlayerScore("15253", 14.0, true, 0),
            RawMflPlayerScore("16593", 11.0, true, 0),
            RawMflPlayerScore("17031", 17.0, true, 0),
            RawMflPlayerScore("17070", 17.0, true, 0),
            RawMflPlayerScore("15751", 26.0, true, 0),
            RawMflPlayerScore("17599", 12.0, true, 0),
            RawMflPlayerScore("99901", 0.0, false, 3600), // 0.0 projection IR/Out scratch
            RawMflPlayerScore("99902", 0.0, false, 3600)  // Free agent
          )
        ),
        RawMflFranchiseLive(
          franchiseId = "0003",
          score = 151.0,
          isHome = true,
          playersCurrentlyPlaying = 0,
          playersYetToPlay = 0,
          gameSecondsRemaining = 0,
          players = listOf(
            RawMflPlayerScore("13592", 36.0, true, 0),
            RawMflPlayerScore("16582", 21.0, true, 0),
            RawMflPlayerScore("13130", 12.0, true, 0),
            RawMflPlayerScore("12626", 8.0, true, 0),
            RawMflPlayerScore("16615", 13.0, true, 0),
            RawMflPlayerScore("15284", 9.0, true, 0),
            RawMflPlayerScore("11244", 24.0, true, 0),
            RawMflPlayerScore("13299", 11.0, true, 0),
            RawMflPlayerScore("0506", 17.0, true, 0),
            RawMflPlayerScore("16174", 0.0, false, 3600) // Active MNF RB on already-leading team
          )
        )
      )
    )

    val snapElim = BestBallAndPaceCalculator.buildLeagueSnapshot(
      config = beerfestConfig,
      week = 14,
      franchisesMap = emptyMap(),
      rawMatchups = listOf(eliminatedRaw),
      playersDb = playersWithIrAndFa,
      projections = beerfestProjections, // 99901 omitted -> 0.0 projection
      breakdowns = emptyMap(),
      previousSnapshot = null,
      nowMillis = 1_000L
    )
    val elimSide = snapElim.matchups.single().mySide("0014")!!
    assertEquals(0, elimSide.totalBestBallChasers)
    assertEquals(0, elimSide.gameSecondsRemaining)
    assertEquals(0.0f, elimSide.winProbability, 0.0f)
    assertEquals("All Final · 9 Optimal", formatMatchupSideProgressLine(elimSide, isBestBall = true))
    assertTrue("No stale BUBBLE tags once all eligible players are Final", elimSide.starters.none { it.isOptimalBubble })
    assertNotNull(snapElim.matchups.single().opponentSide("0014"))
  }

  @Test
  fun consolidatedIdpLimits_mapsGranularDeDtAndCbSToDlAndDbInSolverAndMonteCarlo() {
    val idpConfig = LeagueConfig(
      leagueId = "90001",
      leagueName = "IDP Best Ball",
      year = 2026,
      franchiseId = "0001",
      franchiseName = "Sack Exchange",
      baseUrl = "https://www47.myfantasyleague.com",
      isBestBall = true,
      precision = 1,
      starterCount = 4,
      positionLimits = linkedMapOf(
        "DL" to "1-2",
        "LB" to "1-2",
        "DB" to "1-2"
      )
    )
    val idpPlayersDb = mapOf(
      "d1" to FantasyPlayer("d1", "Garrett, Myles", "DE", NflTeam("CLE")),
      "d2" to FantasyPlayer("d2", "Lawrence, Dexter", "DT", NflTeam("NYG")),
      "l1" to FantasyPlayer("l1", "Warner, Fred", "LB", NflTeam("SFO")),
      "l2" to FantasyPlayer("l2", "Queen, Patrick", "ILB", NflTeam("PIT")),
      "b1" to FantasyPlayer("b1", "Gardner, Sauce", "CB", NflTeam("NYJ")),
      "b2" to FantasyPlayer("b2", "Hamilton, Kyle", "S", NflTeam("BAL")),
      "o1" to FantasyPlayer("o1", "Crosby, Maxx", "DE", NflTeam("LVR")),
      "o2" to FantasyPlayer("o2", "Smith, Roquan", "ILB", NflTeam("BAL")),
      "o3" to FantasyPlayer("o3", "Surtain, Pat", "CB", NflTeam("DEN")),
      "o4" to FantasyPlayer("o4", "Branch, Brian", "S", NflTeam("DET"))
    )
    val idpProjections = mapOf(
      "d1" to 12.0, "d2" to 14.0, "l1" to 13.0, "l2" to 11.0, "b1" to 9.0, "b2" to 15.0,
      "o1" to 14.0, "o2" to 13.0, "o3" to 10.0, "o4" to 11.0
    )

    val rawPool = listOf(
      RawMflPlayerScore("d1", 11.0, true, 0),
      RawMflPlayerScore("l1", 10.0, true, 0),
      RawMflPlayerScore("b1", 8.0, true, 0),
      RawMflPlayerScore("d2", 9.0, true, 0),
      RawMflPlayerScore("b2", 0.0, false, 3600), // MNF Safety (S -> DB) can displace CB Gardner (8.0) in DB1
      RawMflPlayerScore("l2", 0.0, false, 3600)  // MNF ILB (ILB -> LB) cannot displace sole DB; must beat DT Lawrence (9.0) in FLEX
    )
    val optimalIds = BestBallAndPaceCalculator.solveBestBallOptimalStarterIds(
      players = rawPool,
      config = idpConfig,
      playersDb = idpPlayersDb
    )
    assertEquals(setOf("d1", "l1", "d2", "b1"), optimalIds)

    val matchup = RawMflMatchup(
      franchises = listOf(
        RawMflFranchiseLive("0001", 38.0, false, 0, 0, 0, rawPool),
        RawMflFranchiseLive(
          "0002",
          42.0,
          true,
          0,
          0,
          0,
          listOf(
            RawMflPlayerScore("o1", 12.0, true, 0),
            RawMflPlayerScore("o2", 11.0, true, 0),
            RawMflPlayerScore("o3", 10.0, true, 0),
            RawMflPlayerScore("o4", 9.0, true, 0)
          )
        )
      )
    )
    val snap = BestBallAndPaceCalculator.buildLeagueSnapshot(
      config = idpConfig,
      week = 14,
      franchisesMap = emptyMap(),
      rawMatchups = listOf(matchup),
      playersDb = idpPlayersDb,
      projections = idpProjections,
      breakdowns = emptyMap(),
      previousSnapshot = null,
      nowMillis = 1_000L
    )
    val mySide = snap.matchups.single().mySide("0001")!!
    val hamilton = mySide.bench.single { it.playerId == "b2" }
    val queen = mySide.bench.single { it.playerId == "l2" }
    // Hamilton (S -> DB) satisfies DB min=1 directly and only needs > 8.0 (displacing CB Gardner 8.0),
    // whereas Queen (ILB -> LB) cannot displace DB1 and needs > 9.0 (displacing DT Lawrence 9.0 in FLEX)!
    assertEquals(8.0, hamilton.optimalTargetThreshold!!, 0.001)
    assertTrue(hamilton.canCrackOptimal)
    assertEquals(9.0, queen.optimalTargetThreshold!!, 0.001)
    assertTrue(queen.canCrackOptimal)
    assertTrue("Granular IDP chasers must keep winProbability well above 30%: got ${mySide.winProbability}", mySide.winProbability > 0.30f)
    assertTrue("Projected score must reflect IDP chasers displacing 8.0/9.0 bubbles: got ${mySide.projectedScore}", mySide.projectedScore > 42.0)
  }

  @Test
  fun coldBootEmptyPlayersDb_fallsBackGracefullyWithoutZeroingScoreOrWinProb() {
    val rawMatchup = buildBeerfestWeek14RawMatchup()
    val optimalOnEmptyDb = BestBallAndPaceCalculator.solveBestBallOptimalStarterIds(
      players = rawMatchup.franchises.first().players,
      config = beerfestConfig,
      playersDb = emptyMap()
    )
    assertEquals("Empty playersDb on cold boot must fall back to top-N selection instead of 0 starters", 9, optimalOnEmptyDb.size)

    val snap = BestBallAndPaceCalculator.buildLeagueSnapshot(
      config = beerfestConfig,
      week = 14,
      franchisesMap = emptyMap(),
      rawMatchups = listOf(rawMatchup),
      playersDb = emptyMap(),
      projections = beerfestProjections,
      breakdowns = emptyMap(),
      previousSnapshot = null,
      nowMillis = 1_000L
    )
    val mySide = snap.matchups.single().mySide("0014")!!
    assertEquals(9, mySide.starters.size)
    assertTrue("Cold-boot Best Ball projected score must not collapse below current score", mySide.projectedScore >= mySide.score)
    assertTrue("Cold-boot Best Ball winProbability with pending projected players must stay > 0f", mySide.winProbability > 0.0f)
  }

  @Test
  fun leadingFinalTeamVsOpponentWithNegativeLiveRequiredDefense_neverFalselyEliminatesLeader() {
    // Away (0014) is completely Final at 144.0.
    // Home (0003) has 8 Final non-Def starters summing to 145.0, PLUS its ONLY Defense (0506) live at -3.0 (current score = 142.0).
    // Away is currently WINNING 144 to 142 and must NOT be marked 0% eliminated against Home's partial 8-man Final sum!
    val raw = RawMflMatchup(
      franchises = listOf(
        RawMflFranchiseLive(
          franchiseId = "0014",
          score = 144.0,
          isHome = false,
          playersCurrentlyPlaying = 0,
          playersYetToPlay = 0,
          gameSecondsRemaining = 0,
          players = listOf(
            RawMflPlayerScore("15889", 4.0, true, 0),
            RawMflPlayerScore("17030", 23.0, true, 0),
            RawMflPlayerScore("0515", 20.0, true, 0),
            RawMflPlayerScore("15253", 14.0, true, 0),
            RawMflPlayerScore("16593", 11.0, true, 0),
            RawMflPlayerScore("17031", 17.0, true, 0),
            RawMflPlayerScore("17070", 17.0, true, 0),
            RawMflPlayerScore("15751", 26.0, true, 0),
            RawMflPlayerScore("17599", 12.0, true, 0)
          )
        ),
        RawMflFranchiseLive(
          franchiseId = "0003",
          score = 142.0,
          isHome = true,
          playersCurrentlyPlaying = 1,
          playersYetToPlay = 0,
          gameSecondsRemaining = 900,
          players = listOf(
            RawMflPlayerScore("13592", 36.0, true, 0),
            RawMflPlayerScore("16582", 21.0, true, 0),
            RawMflPlayerScore("13130", 14.0, true, 0),
            RawMflPlayerScore("12626", 13.0, true, 0),
            RawMflPlayerScore("16615", 15.0, true, 0),
            RawMflPlayerScore("15284", 11.0, true, 0),
            RawMflPlayerScore("11244", 24.0, true, 0),
            RawMflPlayerScore("13299", 11.0, true, 0), // 8 Final non-Def starters = 145.0
            RawMflPlayerScore("0506", -3.0, true, 900)  // Sole Defense live in 4Q at -3.0 -> total 142.0
          )
        )
      )
    )

    val snap = BestBallAndPaceCalculator.buildLeagueSnapshot(
      config = beerfestConfig,
      week = 14,
      franchisesMap = emptyMap(),
      rawMatchups = listOf(raw),
      playersDb = beerfestPlayersDb,
      projections = beerfestProjections,
      breakdowns = emptyMap(),
      previousSnapshot = null,
      nowMillis = 1_000L
    )
    val away = snap.matchups.single().mySide("0014")!!
    assertTrue(
      "Final leader (144 vs 142 with opponent's sole Def at -3 in 4Q) must be heavily favored, never 0%: got ${away.winProbability}",
      away.winProbability > 0.65f
    )
  }

  @Test
  fun preKickoffZeroZeroBestBall_synthesizesProjectedOptimalStartersWithoutBubbleSpamOrProgressDoubleCount() {
    // Thursday morning 0-0: reconcileLiveMatchups assigned arbitrary playerId-tiebreak isStarter flags (including low-projected 17599 over higher-projected 15751).
    val preKickoffShortBus = buildBeerfestWeek14RawMatchup().franchises.first().let { sb ->
      sb.copy(
        score = 0.0,
        playersCurrentlyPlaying = 0,
        playersYetToPlay = 9,
        gameSecondsRemaining = 9 * 3600,
        players = sb.players.mapIndexed { idx, p ->
          p.copy(score = 0.0, isStarter = idx < 9, gameSecondsRemaining = 3600)
        }
      )
    }
    val preKickoffBigPimpin = buildBeerfestWeek14RawMatchup().franchises[1].let { bp ->
      bp.copy(
        score = 0.0,
        playersCurrentlyPlaying = 0,
        playersYetToPlay = 9,
        gameSecondsRemaining = 9 * 3600,
        players = bp.players.mapIndexed { idx, p ->
          p.copy(score = 0.0, isStarter = idx < 9, gameSecondsRemaining = 3600)
        }
      )
    }

    val snap = BestBallAndPaceCalculator.buildLeagueSnapshot(
      config = beerfestConfig,
      week = 14,
      franchisesMap = emptyMap(),
      rawMatchups = listOf(RawMflMatchup(listOf(preKickoffShortBus, preKickoffBigPimpin))),
      playersDb = beerfestPlayersDb,
      projections = beerfestProjections,
      breakdowns = emptyMap(),
      previousSnapshot = null,
      nowMillis = 1_000L
    )
    val shortBus = snap.matchups.single().mySide("0014")!!
    val starterIds = shortBus.starters.map { it.playerId }.toSet()
    assertTrue("Top projected WR Drake London (15751, Proj 15) must be synthesized into pre-kickoff starters", "15751" in starterIds)
    assertTrue("Top projected QB2 Shedeur Sanders (17031, Proj 21) must be synthesized into pre-kickoff starters", "17031" in starterIds)
    assertTrue("Pre-kickoff 0-0 starters must not be spammed with BUBBLE warnings before any snap is played", shortBus.starters.none { it.isOptimalBubble })
    assertEquals("Pre-kickoff progress line must sum 15 roster contenders without (+6 chase) double-count", "0 live · 15 yet · 0 set", formatMatchupSideProgressLine(shortBus, isBestBall = true))
  }

  @Test
  fun preKickoffRosterWithByeWeekPlayerAtZeroSeconds_stillSynthesizesProjectedOptimalStartersWithoutBubbleSpam() {
    // Before TNF kickoff, reconcileLiveMatchups sets rem=0 on Bye-week players (e.g. Bills 0501 on BUF bye).
    // That Bye player's rem=0 must NOT trick buildFranchiseSide into thinking the slate has begun!
    val preKickoffWithBye = buildBeerfestWeek14RawMatchup().franchises.first().let { sb ->
      sb.copy(
        score = 0.0,
        playersCurrentlyPlaying = 0,
        playersYetToPlay = 9,
        gameSecondsRemaining = 8 * 3600,
        players = sb.players.mapIndexed { idx, p ->
          val isByePlayer = p.playerId == "0501" // BUF on Bye -> rem = 0
          p.copy(
            score = 0.0,
            isStarter = idx < 9,
            gameSecondsRemaining = if (isByePlayer) 0 else 3600
          )
        }
      )
    }
    val preKickoffOpponent = buildBeerfestWeek14RawMatchup().franchises[1].let { bp ->
      bp.copy(
        score = 0.0,
        playersCurrentlyPlaying = 0,
        playersYetToPlay = 9,
        gameSecondsRemaining = 9 * 3600,
        players = bp.players.mapIndexed { idx, p ->
          p.copy(score = 0.0, isStarter = idx < 9, gameSecondsRemaining = 3600)
        }
      )
    }
    val projectionsWithByeZero = beerfestProjections + ("0501" to 0.0)

    val snap = BestBallAndPaceCalculator.buildLeagueSnapshot(
      config = beerfestConfig,
      week = 14,
      franchisesMap = emptyMap(),
      rawMatchups = listOf(RawMflMatchup(listOf(preKickoffWithBye, preKickoffOpponent))),
      playersDb = beerfestPlayersDb,
      projections = projectionsWithByeZero,
      breakdowns = emptyMap(),
      previousSnapshot = null,
      nowMillis = 1_000L,
      byeTeams = setOf("BUF")
    )
    val shortBus = snap.matchups.single().mySide("0014")!!
    val starterIds = shortBus.starters.map { it.playerId }.toSet()
    assertTrue("Top projected WR Drake London (15751) must still be synthesized into pre-kickoff starters when roster has a Bye player", "15751" in starterIds)
    assertFalse("Bye-week 0-pt player (0501) must not be placed in pre-kickoff starters", "0501" in starterIds)
    assertTrue("Pre-kickoff starters must still suppress premature BUBBLE tags when roster has a Bye player", shortBus.starters.none { it.isOptimalBubble })
  }

  @Test
  fun soleActiveDefenseLeadingFinishedOpponentByOnePoint_canLosePointsInDrawsUnlessProtectedByFinishedSubstitute() {
    // Away (0014) leads 145 to 144 against completely finished Home (0003 = 144 Final),
    // with 8 Final starters summing to 139 + ONLY ONE Defense (0515) active in Q2 at 6.0 pts (rem=2400, proj=5.0).
    // Because points-allowed deductions can drop 0515 from 6.0 to <= 4.0, Away must NOT receive 99% win probability!
    val unprotectedAway = RawMflFranchiseLive(
      franchiseId = "0014",
      score = 145.0,
      isHome = false,
      playersCurrentlyPlaying = 1,
      playersYetToPlay = 0,
      gameSecondsRemaining = 2400,
      players = listOf(
        RawMflPlayerScore("15889", 5.0, true, 0),
        RawMflPlayerScore("17030", 23.0, true, 0),
        RawMflPlayerScore("15253", 14.0, true, 0),
        RawMflPlayerScore("16593", 11.0, true, 0),
        RawMflPlayerScore("17031", 17.0, true, 0),
        RawMflPlayerScore("17070", 17.0, true, 0),
        RawMflPlayerScore("15751", 26.0, true, 0),
        RawMflPlayerScore("17599", 26.0, true, 0), // 8 Final non-Def starters = 139.0
        RawMflPlayerScore("0515", 6.0, true, 2400)  // Sole Defense still playing -> total 145.0
      )
    )
    val finishedHome = RawMflFranchiseLive(
      franchiseId = "0003",
      score = 144.0,
      isHome = true,
      playersCurrentlyPlaying = 0,
      playersYetToPlay = 0,
      gameSecondsRemaining = 0,
      players = listOf(
        RawMflPlayerScore("13592", 30.0, true, 0),
        RawMflPlayerScore("16582", 20.0, true, 0),
        RawMflPlayerScore("13130", 12.0, true, 0),
        RawMflPlayerScore("12626", 8.0, true, 0),
        RawMflPlayerScore("16615", 13.0, true, 0),
        RawMflPlayerScore("15284", 9.0, true, 0),
        RawMflPlayerScore("11244", 24.0, true, 0),
        RawMflPlayerScore("13299", 11.0, true, 0),
        RawMflPlayerScore("0506", 17.0, true, 0) // 9 Final starters = 144.0
      )
    )

    val snapUnprotected = BestBallAndPaceCalculator.buildLeagueSnapshot(
      config = beerfestConfig,
      week = 14,
      franchisesMap = emptyMap(),
      rawMatchups = listOf(RawMflMatchup(listOf(unprotectedAway, finishedHome))),
      playersDb = beerfestPlayersDb,
      projections = beerfestProjections,
      breakdowns = emptyMap(),
      previousSnapshot = null,
      nowMillis = 1_000L
    )
    val awayUnprotectedWin = snapUnprotected.matchups.single().mySide("0014")!!.winProbability
    assertTrue(
      "1-pt lead with sole live Defense must reflect downside loss risk (< 92%), not 99%: got $awayUnprotectedWin",
      awayUnprotectedWin < 0.92f
    )

    // Conversely, if Away ALSO has a finished substitute Defense (0501) on the bench at 6.0 Final,
    // Best Ball lineup selection swaps in 0501 whenever 0515 drops, locking 145 > 144 -> 100% Win!
    val protectedAway = unprotectedAway.copy(
      players = unprotectedAway.players + RawMflPlayerScore("0501", 6.0, false, 0)
    )
    val snapProtected = BestBallAndPaceCalculator.buildLeagueSnapshot(
      config = beerfestConfig,
      week = 14,
      franchisesMap = emptyMap(),
      rawMatchups = listOf(RawMflMatchup(listOf(protectedAway, finishedHome))),
      playersDb = beerfestPlayersDb,
      projections = beerfestProjections,
      breakdowns = emptyMap(),
      previousSnapshot = null,
      nowMillis = 1_000L
    )
    assertEquals(1.0f, snapProtected.matchups.single().mySide("0014")!!.winProbability, 0.0f)
  }

  @Test
  fun standardLeagueStarterMissingProjectionAtHalftime_projectsCurrentScoreWithoutBestBallPaceLeak() {
    val standardConfig = beerfestConfig.copy(
      leagueId = "77701",
      leagueName = "Wyoming Valley Standard",
      isBestBall = false,
      precision = 2
    )
    val projectionsMissingEtienne = beerfestProjections - "15253"
    val raw = RawMflMatchup(
      franchises = listOf(
        RawMflFranchiseLive(
          franchiseId = "0014",
          score = 4.0,
          isHome = false,
          playersCurrentlyPlaying = 1,
          playersYetToPlay = 0,
          gameSecondsRemaining = 1800,
          players = listOf(
            // Unprojected starter with 4.0 pts at halftime (rem = 1800) in a STANDARD league
            RawMflPlayerScore("15253", 4.0, true, 1800)
          )
        ),
        RawMflFranchiseLive(
          franchiseId = "0003",
          score = 10.0,
          isHome = true,
          playersCurrentlyPlaying = 0,
          playersYetToPlay = 0,
          gameSecondsRemaining = 0,
          players = listOf(
            RawMflPlayerScore("13592", 10.0, true, 0)
          )
        )
      )
    )

    val snap = BestBallAndPaceCalculator.buildLeagueSnapshot(
      config = standardConfig,
      week = 14,
      franchisesMap = emptyMap(),
      rawMatchups = listOf(raw),
      playersDb = beerfestPlayersDb,
      projections = projectionsMissingEtienne,
      breakdowns = emptyMap(),
      previousSnapshot = null,
      nowMillis = 1_000L
    )
    val mySide = snap.matchups.single().mySide("0014")!!
    val etienne = mySide.starters.single()
    assertEquals("Standard unprojected halftime starter must stay at 4.0 (never 6.6)", 4.0, etienne.livePaceProjection, 0.0001)
    assertEquals("Standard team projectedScore must stay 4.0", 4.0, mySide.projectedScore, 0.0001)
  }

  @Test
  fun bestBallLiveZeroPointDefenseMissingProjection_staysActiveAndNeverDisplaysFalseZeroOrHundred() {
    // Trailing 139 to 141 with 8 Final starters (139) + sole live Defense (0515) at 0.0 pts at halftime (rem = 1800)
    // when MFL's projection feed omitted Defense projections (preProj = 0.0).
    val projectionsMissingDefs = beerfestProjections - "0515" - "0501"
    val awayWithLiveUnprojectedZeroDef = RawMflFranchiseLive(
      franchiseId = "0014",
      score = 139.0,
      isHome = false,
      playersCurrentlyPlaying = 1,
      playersYetToPlay = 0,
      gameSecondsRemaining = 1800,
      players = listOf(
        RawMflPlayerScore("15889", 5.0, true, 0),
        RawMflPlayerScore("17030", 23.0, true, 0),
        RawMflPlayerScore("15253", 14.0, true, 0),
        RawMflPlayerScore("16593", 11.0, true, 0),
        RawMflPlayerScore("17031", 17.0, true, 0),
        RawMflPlayerScore("17070", 17.0, true, 0),
        RawMflPlayerScore("15751", 26.0, true, 0),
        RawMflPlayerScore("17599", 26.0, true, 0),
        RawMflPlayerScore("0515", 0.0, true, 1800) // Live Defense at 0.0 pts (21-27 PA) with missing projection
      )
    )
    val finishedHome141 = RawMflFranchiseLive(
      franchiseId = "0003",
      score = 141.0,
      isHome = true,
      playersCurrentlyPlaying = 0,
      playersYetToPlay = 0,
      gameSecondsRemaining = 0,
      players = listOf(
        RawMflPlayerScore("13592", 27.0, true, 0),
        RawMflPlayerScore("16582", 20.0, true, 0),
        RawMflPlayerScore("13130", 12.0, true, 0),
        RawMflPlayerScore("12626", 8.0, true, 0),
        RawMflPlayerScore("16615", 13.0, true, 0),
        RawMflPlayerScore("15284", 9.0, true, 0),
        RawMflPlayerScore("11244", 24.0, true, 0),
        RawMflPlayerScore("13299", 11.0, true, 0),
        RawMflPlayerScore("0506", 17.0, true, 0)
      )
    )

    val snap = BestBallAndPaceCalculator.buildLeagueSnapshot(
      config = beerfestConfig,
      week = 14,
      franchisesMap = emptyMap(),
      rawMatchups = listOf(RawMflMatchup(listOf(awayWithLiveUnprojectedZeroDef, finishedHome141))),
      playersDb = beerfestPlayersDb,
      projections = projectionsMissingDefs,
      breakdowns = emptyMap(),
      previousSnapshot = null,
      nowMillis = 1_000L
    )
    val away = snap.matchups.single().mySide("0014")!!
    assertEquals(1800, away.gameSecondsRemaining)
    assertTrue(
      "Live 0-pt Defense missing projection must keep matchup active (winProb in 15%..65%, never 0%): got ${away.winProbability}",
      away.winProbability in 0.15f..0.65f
    )
  }

  @Test
  fun bestBallLiveNetZeroBreakdownPlayerMissingProjection_staysActiveWhileMidGameIrBenchScratchStaysInactive() {
    val playersWithIr = beerfestPlayersDb + (
      "99901" to FantasyPlayer("99901", "Injured Scratch", "WR", NflTeam("JAC"))
    )
    val projectionsMissingMeyers = beerfestProjections - "14127"

    // Case A: Meyers (14127) is missing projection, currently 0.0 pts in Q2 (rem=1800), but has recorded on-field stats
    // netting to 0.0 (20 rec yds +2.0, 1 fumble lost -2.0 = 0.0) -> must stay active!
    val netZeroBreakdowns = mapOf(
      "14127" to listOf(
        ScoringBreakdownLine("Receiving Yards", "20", 2.0),
        ScoringBreakdownLine("Fumbles Lost", "1", -2.0)
      )
    )
    val awayWithNetZeroActiveChaser = RawMflFranchiseLive(
      franchiseId = "0014",
      score = 144.0,
      isHome = false,
      playersCurrentlyPlaying = 0,
      playersYetToPlay = 0,
      gameSecondsRemaining = 0,
      players = listOf(
        RawMflPlayerScore("15889", 4.0, true, 0),
        RawMflPlayerScore("17030", 23.0, true, 0),
        RawMflPlayerScore("0515", 20.0, true, 0),
        RawMflPlayerScore("15253", 14.0, true, 0),
        RawMflPlayerScore("16593", 11.0, true, 0),
        RawMflPlayerScore("17031", 17.0, true, 0),
        RawMflPlayerScore("17070", 17.0, true, 0),
        RawMflPlayerScore("15751", 26.0, true, 0),
        RawMflPlayerScore("17599", 12.0, true, 0),
        RawMflPlayerScore("14127", 0.0, false, 1800) // Bench WR with net-0.0 breakdowns in live game
      )
    )
    val finishedHome145 = RawMflFranchiseLive(
      franchiseId = "0003",
      score = 145.0,
      isHome = true,
      playersCurrentlyPlaying = 0,
      playersYetToPlay = 0,
      gameSecondsRemaining = 0,
      players = listOf(
        RawMflPlayerScore("13592", 30.0, true, 0),
        RawMflPlayerScore("16582", 21.0, true, 0),
        RawMflPlayerScore("13130", 12.0, true, 0),
        RawMflPlayerScore("12626", 8.0, true, 0),
        RawMflPlayerScore("16615", 13.0, true, 0),
        RawMflPlayerScore("15284", 9.0, true, 0),
        RawMflPlayerScore("11244", 24.0, true, 0),
        RawMflPlayerScore("13299", 11.0, true, 0),
        RawMflPlayerScore("0506", 17.0, true, 0)
      )
    )

    val snapActive = BestBallAndPaceCalculator.buildLeagueSnapshot(
      config = beerfestConfig,
      week = 14,
      franchisesMap = emptyMap(),
      rawMatchups = listOf(RawMflMatchup(listOf(awayWithNetZeroActiveChaser, finishedHome145))),
      playersDb = playersWithIr,
      projections = projectionsMissingMeyers,
      breakdowns = netZeroBreakdowns,
      previousSnapshot = null,
      nowMillis = 1_000L
    )
    val activeSide = snapActive.matchups.single().mySide("0014")!!
    assertEquals(1800, activeSide.gameSecondsRemaining)
    assertTrue("Live net-0 breakdown chaser must keep winProbability >= 1%", activeSide.winProbability >= 0.01f)

    // Case B: Replace Meyers with 99901 (IR bench scratch: 0.0 score, 0.0 projection, empty breakdowns, rem=1800 during team's live game)
    val awayWithMidGameIrScratch = awayWithNetZeroActiveChaser.copy(
      players = awayWithNetZeroActiveChaser.players.dropLast(1) + RawMflPlayerScore("99901", 0.0, false, 1800)
    )
    val snapIr = BestBallAndPaceCalculator.buildLeagueSnapshot(
      config = beerfestConfig,
      week = 14,
      franchisesMap = emptyMap(),
      rawMatchups = listOf(RawMflMatchup(listOf(awayWithMidGameIrScratch, finishedHome145))),
      playersDb = playersWithIr,
      projections = projectionsMissingMeyers,
      breakdowns = emptyMap(),
      previousSnapshot = null,
      nowMillis = 1_000L
    )
    val irSide = snapIr.matchups.single().mySide("0014")!!
    assertEquals(0, irSide.gameSecondsRemaining)
    assertEquals("Mid-game IR bench scratch with 0 proj & 0 stats must not revive eliminated team", 0.0f, irSide.winProbability, 0.0f)

    // Case C: Even if an inactive/IR 0-proj player was synthesized into isStarter=true as the roster's sole TE
    // (0.0 score, 0.0 projection, empty breakdowns, rem=1800), lack of participation evidence keeps him inactive!
    val projectionsWithZeroTe = projectionsMissingMeyers + ("15889" to 0.0)
    val awayWithSynthesizedIrStarter = awayWithNetZeroActiveChaser.copy(
      score = 140.0,
      players = listOf(
        RawMflPlayerScore("15889", 0.0, true, 1800), // Sole TE on IR (synthesized isStarter=true, 0 proj, 0 stats)
        RawMflPlayerScore("17030", 23.0, true, 0),
        RawMflPlayerScore("0515", 20.0, true, 0),
        RawMflPlayerScore("15253", 14.0, true, 0),
        RawMflPlayerScore("16593", 11.0, true, 0),
        RawMflPlayerScore("17031", 17.0, true, 0),
        RawMflPlayerScore("17070", 17.0, true, 0),
        RawMflPlayerScore("15751", 26.0, true, 0),
        RawMflPlayerScore("17599", 12.0, true, 0)
      )
    )
    val snapIrStarter = BestBallAndPaceCalculator.buildLeagueSnapshot(
      config = beerfestConfig,
      week = 14,
      franchisesMap = emptyMap(),
      rawMatchups = listOf(RawMflMatchup(listOf(awayWithSynthesizedIrStarter, finishedHome145))),
      playersDb = playersWithIr,
      projections = projectionsWithZeroTe,
      breakdowns = emptyMap(),
      previousSnapshot = null,
      nowMillis = 1_000L
    )
    val irStarterSide = snapIrStarter.matchups.single().mySide("0014")!!
    assertEquals(0, irStarterSide.gameSecondsRemaining)
    assertEquals("Synthesized IR starter with 0 proj & 0 stats must not prevent final 0% probability", 0.0f, irStarterSide.winProbability, 0.0f)
  }
}
