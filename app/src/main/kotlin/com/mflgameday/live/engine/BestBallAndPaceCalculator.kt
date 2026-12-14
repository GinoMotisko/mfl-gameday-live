package com.mflgameday.live.engine

import com.mflgameday.live.data.MflAjaxPlayerMeta
import com.mflgameday.live.data.RawMflFranchiseLive
import com.mflgameday.live.data.RawMflMatchup
import com.mflgameday.live.data.RawMflPlayerScore
import com.mflgameday.live.model.AnnouncementScope
import com.mflgameday.live.model.BenchInsight
import com.mflgameday.live.model.ExposureRole
import com.mflgameday.live.model.FantasyMatchup
import com.mflgameday.live.model.FantasyPlayer
import com.mflgameday.live.model.FranchiseInfo
import com.mflgameday.live.model.FranchiseMatchupSide
import com.mflgameday.live.model.GameEvent
import com.mflgameday.live.model.GameEventKind
import com.mflgameday.live.model.LeagueConfig
import com.mflgameday.live.model.LeagueLiveSnapshot
import com.mflgameday.live.model.PlayerCrossLeagueExposure
import com.mflgameday.live.model.PlayerLiveScore
import com.mflgameday.live.model.ScoringBreakdownLine
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.round
import kotlin.math.sqrt

/**
 * Builds enriched [LeagueLiveSnapshot]s with:
 * - Live Pace Projected Scores (`currentScore + remainingClockFraction * preGameProjection`)
 * - Logistic Live Win Probability (`0.02..0.98`) scaled by remaining game variance
 * - Best Ball (`isBestBall == true`) optimal-bubble & live bench contender intelligence
 * - Standard-league "Bench Outscoring Starter" insights
 * - Multi-League Cross-Exposure ("Rooting Guide" & Conflict Player detection)
 */
object BestBallAndPaceCalculator {

  private val positionOrder = listOf("QB", "RB", "WR", "TE", "PK", "Def", "ST", "DL", "DE", "DT", "LB", "CB", "S", "DB")
  private val patKickParenRegex = Regex("""\([^)]*\b(?:kick|extra point|pat)\b[^)]*\)\s*$""", RegexOption.IGNORE_CASE)
  private val extraPointClauseRegex = Regex("""\b[A-Z][a-zA-Z]*\.[\w'-]+\s+extra\s+point\b.*$""", RegexOption.IGNORE_CASE)
  private val centerHolderRegex = Regex("""\bCenter-[^,.]+(?:,\s*Holder-[^,.]+)?""", RegexOption.IGNORE_CASE)
  private val injuryClauseRegex = Regex(
    """(?:\*\*\s*Injury Update:.*$|\b[A-Z]{2,4}-[A-Z][a-zA-Z]*\.[\w'-]+\s+was\s+injured[^.]*\.?)""",
    RegexOption.IGNORE_CASE
  )
  private val intendedForRegex = Regex(
    """\bintended\s+for\s+[A-Z][a-zA-Z]*\.(?:St\.\s*)?[A-Z][\w'-]+(?:\s+(?:Jr\.?|Sr\.?|II|III|IV|V))?""",
    RegexOption.IGNORE_CASE
  )
  private val parenClauseRegex = Regex("""\([^)]*\)|\[[^\]]*\]""")

  fun buildLeagueSnapshot(
    config: LeagueConfig,
    week: Int,
    franchisesMap: Map<String, FranchiseInfo>,
    rawMatchups: List<RawMflMatchup>,
    playersDb: Map<String, FantasyPlayer>,
    projections: Map<String, Double>,
    breakdowns: Map<String, List<ScoringBreakdownLine>>,
    previousSnapshot: LeagueLiveSnapshot?,
    nowMillis: Long,
    ajaxPlayers: Map<String, MflAjaxPlayerMeta> = emptyMap(),
    byeTeams: Set<String> = emptySet()
  ): LeagueLiveSnapshot {
    val prevPlayerScores = HashMap<String, Double>()
    val prevFranchiseScores = HashMap<String, Double>()
    previousSnapshot?.matchups?.forEach { m ->
      m.franchises.forEach { f ->
        prevFranchiseScores[f.franchiseId] = f.score
        (f.starters + f.bench).forEach { p -> prevPlayerScores["${f.franchiseId}_${p.playerId}"] = p.score }
      }
    }

    val builtMatchups = rawMatchups.mapIndexedNotNull { index, raw ->
      if (raw.franchises.isEmpty()) return@mapIndexedNotNull null
      val awayRaw = raw.franchises.firstOrNull { !it.isHome } ?: raw.franchises.first()
      val homeRaw = raw.franchises.firstOrNull { it.isHome && it.franchiseId != awayRaw.franchiseId }
        ?: raw.franchises.getOrNull(1)
        ?: RawMflFranchiseLive(
          franchiseId = "AVG",
          score = awayRaw.score,
          isHome = true,
          playersCurrentlyPlaying = 0,
          playersYetToPlay = 0,
          gameSecondsRemaining = 0,
          players = emptyList()
        )

      val awaySide = buildFranchiseSide(
        raw = awayRaw,
        config = config,
        franchisesMap = franchisesMap,
        playersDb = playersDb,
        projections = projections,
        breakdowns = breakdowns,
        prevPlayerScores = prevPlayerScores,
        prevFranchiseScores = prevFranchiseScores,
        ajaxPlayers = ajaxPlayers,
        byeTeams = byeTeams
      )
      val homeSide = buildFranchiseSide(
        raw = homeRaw,
        config = config,
        franchisesMap = franchisesMap,
        playersDb = playersDb,
        projections = projections,
        breakdowns = breakdowns,
        prevPlayerScores = prevPlayerScores,
        prevFranchiseScores = prevFranchiseScores,
        ajaxPlayers = ajaxPlayers,
        byeTeams = byeTeams
      )

      val hasRosterPlayers = awaySide.starters.isNotEmpty() || awaySide.bench.isNotEmpty() ||
        homeSide.starters.isNotEmpty() || homeSide.bench.isNotEmpty()
      val (finalAwaySide, finalHomeSide) = if (config.isBestBall && hasRosterPlayers) {
        val sim = simulateBestBallMatchup(
          config = config,
          week = week,
          away = awaySide,
          home = homeSide,
          playersDb = playersDb,
          hasLeagueProjections = projections.isNotEmpty(),
          ajaxPlayers = ajaxPlayers,
          byeTeams = byeTeams
        )
        awaySide.copy(projectedScore = sim.awayProjectedScore, winProbability = sim.awayWinProb) to
          homeSide.copy(projectedScore = sim.homeProjectedScore, winProbability = sim.homeWinProb)
      } else {
        val (awayWinProb, homeWinProb) = computeWinProbabilities(awaySide, homeSide)
        awaySide.copy(winProbability = awayWinProb) to homeSide.copy(winProbability = homeWinProb)
      }
      val involvesMe = finalAwaySide.franchiseId == config.franchiseId || finalHomeSide.franchiseId == config.franchiseId

      FantasyMatchup(
        id = "${config.leagueId}_w${week}_m${index}_${finalAwaySide.franchiseId}_${finalHomeSide.franchiseId}",
        leagueId = config.leagueId,
        away = finalAwaySide,
        home = finalHomeSide,
        involvesMyFranchise = involvesMe
      )
    }.sortedWith(
      compareByDescending<FantasyMatchup> { it.involvesMyFranchise }
    )

    return LeagueLiveSnapshot(
      config = config,
      week = week,
      franchises = franchisesMap,
      matchups = builtMatchups,
      updatedAtMillis = nowMillis
    )
  }

  private fun buildFranchiseSide(
    raw: RawMflFranchiseLive,
    config: LeagueConfig,
    franchisesMap: Map<String, FranchiseInfo>,
    playersDb: Map<String, FantasyPlayer>,
    projections: Map<String, Double>,
    breakdowns: Map<String, List<ScoringBreakdownLine>>,
    prevPlayerScores: Map<String, Double>,
    prevFranchiseScores: Map<String, Double>,
    ajaxPlayers: Map<String, MflAjaxPlayerMeta> = emptyMap(),
    byeTeams: Set<String> = emptySet()
  ): FranchiseMatchupSide {
    val fInfo = franchisesMap[raw.franchiseId]
    val fName = fInfo?.name ?: if (raw.franchiseId == "AVG") "League Average" else "Team ${raw.franchiseId}"

    val hasLeagueProjections = projections.isNotEmpty()
    val byeTeamsUpper = byeTeams.mapTo(HashSet()) { it.uppercase() }
    val mappedPlayers = raw.players.map { p ->
      // When MFL's league-specific `projectedScores` feed is available, respect 0.0 for Bye/Out/Inactive players
      // instead of inventing phantom position-average points; only fall back if projections couldn't be fetched at all.
      val rawPos = ajaxPlayers[p.playerId]?.lineupPos?.ifBlank { null }
        ?: ajaxPlayers[p.playerId]?.rulePos?.ifBlank { null }
        ?: playersDb[p.playerId]?.position
      val preProj = if (hasLeagueProjections) {
        projections[p.playerId] ?: 0.0
      } else {
        defaultPositionProjection(rawPos)
      }
      val remFraction = (p.gameSecondsRemaining.coerceIn(0, 3600) / 3600.0)
      val pBreakdowns = breakdowns[p.playerId].orEmpty()
      val livePace = if (!config.isBestBall || preProj > 0.05) {
        // Standard (!config.isBestBall) lineups strictly preserve pre-existing `score + preProj * remFraction` math.
        p.score + (preProj * remFraction)
      } else {
        val teamCode = (ajaxPlayers[p.playerId]?.nflTeam?.ifBlank { null }
          ?: playersDb[p.playerId]?.team?.code)?.uppercase()
        val isByeOrFa = teamCode == "FA" || teamCode == "FA*" || (teamCode != null && teamCode in byeTeamsUpper)
        val isDefUnit = playersDb[p.playerId]?.isDefensiveTeamUnit == true || isDefensiveUnitPosition(rawPos)
        val isOtherUnit = !isDefUnit && isTeamOrCoachUnit(p.playerId, playersDb, ajaxPlayers)
        when {
          isByeOrFa || p.gameSecondsRemaining <= 0 -> p.score
          isDefUnit && p.gameSecondsRemaining in 1..3599 ->
            if (p.score >= 5.5) p.score else p.score + (3.2 * remFraction)
          isDefUnit -> p.score + (5.5 * remFraction)
          isOtherUnit -> p.score + ((defaultPositionProjection(rawPos) * 0.75) * remFraction)
          p.gameSecondsRemaining in 1..3599 && p.score > 0.05 -> {
            // Best Ball unprojected skill/IDP backup who has already scored in an active live game
            val elapsedFrac = (1.0 - remFraction).coerceAtLeast(0.15)
            p.score + (((p.score / elapsedFrac) * 0.65).coerceAtMost(22.0) * remFraction)
          }
          p.gameSecondsRemaining in 1..3599 && (pBreakdowns.isNotEmpty() || p.isStarter) ->
            p.score + ((defaultPositionProjection(rawPos) * 0.45) * remFraction)
          else -> p.score
        }
      }
      val prevPScore = prevPlayerScores["${raw.franchiseId}_${p.playerId}"]
      val pDelta = if (prevPScore != null && p.score > prevPScore) (p.score - prevPScore) else 0.0
      PlayerLiveScore(
        playerId = p.playerId,
        score = p.score,
        isStarter = p.isStarter,
        gameSecondsRemaining = p.gameSecondsRemaining,
        preGameProjection = preProj,
        livePaceProjection = livePace,
        breakdowns = pBreakdowns,
        scoreDeltaRecent = pDelta
      )
    }

    var starters = mappedPlayers.filter { it.isStarter }.sortedWith(playerComparator(playersDb))
    var bench = mappedPlayers.filter { !it.isStarter }.sortedWith(playerComparator(playersDb))
    val hasAnyStartedOrScored = mappedPlayers.any { p ->
      val teamCode = (ajaxPlayers[p.playerId]?.nflTeam?.ifBlank { null }
        ?: playersDb[p.playerId]?.team?.code)?.uppercase()
      val isByeOrFa = teamCode == "FA" || teamCode == "FA*" || (teamCode != null && teamCode in byeTeamsUpper)
      when {
        abs(p.score) > 0.0001 -> true
        p.breakdowns.isNotEmpty() -> true
        isByeOrFa -> false
        p.gameSecondsRemaining in 1..3599 -> true
        p.gameSecondsRemaining <= 0 -> !hasLeagueProjections || p.preGameProjection > 0.05
        else -> false
      }
    }

    // In Best Ball leagues pre-kickoff (0-0, no games started yet, ignoring Bye/FA 0s) or before starter flags exist,
    // synthesize projected optimal starters respecting position limits instead of arbitrary playerId tie-breaks.
    if (config.isBestBall && mappedPlayers.isNotEmpty() && (starters.isEmpty() || !hasAnyStartedOrScored)) {
      val syntheticRaw = mappedPlayers.map { p ->
        RawMflPlayerScore(
          playerId = p.playerId,
          score = max(p.score, p.livePaceProjection),
          isStarter = false,
          gameSecondsRemaining = p.gameSecondsRemaining
        )
      }
      val starterIds = solveBestBallOptimalStarterIds(
        players = syntheticRaw,
        config = config,
        playersDb = playersDb,
        ajaxPlayers = ajaxPlayers,
        byeTeams = byeTeamsUpper
      )
      starters = mappedPlayers.filter { it.playerId in starterIds }
        .map { it.copy(isStarter = true) }
        .sortedWith(playerComparator(playersDb))
      bench = mappedPlayers.filter { it.playerId !in starterIds }
        .map { it.copy(isStarter = false) }
        .sortedWith(playerComparator(playersDb))
    }

    // Position-legal Best Ball bubble & contender threshold solver
    if (config.isBestBall && starters.isNotEmpty()) {
      val analyzed = analyzeBestBallBubbleAndChasers(
        starters = starters,
        bench = bench,
        config = config,
        playersDb = playersDb,
        hasLeagueProjections = hasLeagueProjections,
        ajaxPlayers = ajaxPlayers,
        byeTeamsUpper = byeTeamsUpper,
        suppressBubbleTags = !hasAnyStartedOrScored
      )
      starters = analyzed.first
      bench = analyzed.second
    }

    // Bench insights (Standard: bench outscored a finished/4Q starter; never compare against unplayed starters!)
    val insights = ArrayList<BenchInsight>()
    if (!config.isBestBall) {
      for (b in bench) {
        if (b.score <= 0.0) continue
        val bPlayer = playersDb[b.playerId] ?: continue
        val worstFinishedOrLateStarter = starters
          .filter {
            playersDb[it.playerId]?.position == bPlayer.position &&
              it.gameSecondsRemaining <= 900
          }
          .minByOrNull { max(it.score, it.livePaceProjection) }
          ?: continue
        val expectedStarterFinish = max(worstFinishedOrLateStarter.score, worstFinishedOrLateStarter.livePaceProjection)
        val swing = b.score - worstFinishedOrLateStarter.score
        if (b.score - expectedStarterFinish >= 3.0 && swing >= 3.0) {
          val sPlayer = playersDb[worstFinishedOrLateStarter.playerId]
          insights.add(
            BenchInsight(
              benchPlayerName = bPlayer.displayName,
              benchScore = b.score,
              targetStarterName = sPlayer?.displayName ?: worstFinishedOrLateStarter.playerId,
              starterScore = worstFinishedOrLateStarter.score,
              position = bPlayer.position,
              pointSwing = swing
            )
          )
        }
      }
    }

    // Accurate Playing / Yet-to-Play / Final counts across counting slots + Best Ball bench chasers
    val trackedPool = if (config.isBestBall && starters.isEmpty()) mappedPlayers else starters
    val playingCount = if (trackedPool.isNotEmpty()) trackedPool.count { it.isPlayingNow } else raw.playersCurrentlyPlaying
    val yetCount = if (trackedPool.isNotEmpty()) trackedPool.count { it.isYetToPlay } else raw.playersYetToPlay
    val finalCount = trackedPool.count { it.isFinal }

    val eligibleBenchChasers = if (config.isBestBall) {
      bench.filter { it.optimalTargetThreshold != null }
    } else {
      emptyList()
    }
    val benchChasersLive = eligibleBenchChasers.count { it.isPlayingNow }
    val benchChasersYet = eligibleBenchChasers.count { it.isYetToPlay }
    val primeChasers = if (config.isBestBall) bench.count { it.canCrackOptimal } else 0
    val longshotChasers = if (config.isBestBall) bench.count { !it.canCrackOptimal && it.optimalTargetThreshold != null } else 0

    val effectiveGameSecondsRemaining = if (config.isBestBall && (starters.isNotEmpty() || bench.isNotEmpty())) {
      val activeStarterRem = starters
        .filter { isActiveContenderForBestBall(it, playersDb, hasLeagueProjections, ajaxPlayers, byeTeamsUpper) }
        .sumOf { it.gameSecondsRemaining }
      val activeBenchRem = eligibleBenchChasers.sumOf { it.gameSecondsRemaining }
      activeStarterRem + activeBenchRem
    } else {
      raw.gameSecondsRemaining.takeIf { it > 0 } ?: starters.sumOf { it.gameSecondsRemaining }
    }

    val projTotal = if (starters.isNotEmpty()) {
      val starterScoreSum = starters.sumOf { it.score }
      val bonusAdjustment = raw.score - starterScoreSum // Preserves home-field / team adjustments!
      if (config.isBestBall && bench.isNotEmpty()) {
        val projectedRawPool = (starters + bench).map { p ->
          RawMflPlayerScore(
            playerId = p.playerId,
            score = max(p.score, p.livePaceProjection),
            isStarter = p.isStarter,
            gameSecondsRemaining = p.gameSecondsRemaining
          )
        }
        val projOptimalIds = solveBestBallOptimalStarterIds(
          players = projectedRawPool,
          config = config,
          playersDb = playersDb,
          ajaxPlayers = ajaxPlayers
        )
        val projOptimalSum = (starters + bench)
          .filter { it.playerId in projOptimalIds }
          .sumOf { max(it.score, it.livePaceProjection) }
        projOptimalSum + bonusAdjustment
      } else {
        starters.sumOf { it.livePaceProjection } + bonusAdjustment
      }
    } else {
      raw.score
    }

    val prevFScore = prevFranchiseScores[raw.franchiseId]
    val fDelta = if (prevFScore != null && raw.score > prevFScore) (raw.score - prevFScore) else 0.0

    return FranchiseMatchupSide(
      franchiseId = raw.franchiseId,
      franchiseName = fName,
      logoUrl = fInfo?.logoUrl ?: fInfo?.iconUrl,
      score = raw.score,
      projectedScore = max(raw.score, projTotal),
      isHome = raw.isHome,
      playersCurrentlyPlaying = playingCount,
      playersYetToPlay = yetCount,
      playersFinal = finalCount,
      gameSecondsRemaining = effectiveGameSecondsRemaining,
      benchChasersPlaying = benchChasersLive,
      benchChasersYetToPlay = benchChasersYet,
      primeChasersCount = primeChasers,
      longshotChasersCount = longshotChasers,
      starters = starters,
      bench = bench,
      benchInsights = insights.sortedByDescending { it.pointSwing }.take(3),
      recentScoreDelta = fDelta
    )
  }

  internal fun computeWinProbabilities(
    away: FranchiseMatchupSide,
    home: FranchiseMatchupSide
  ): Pair<Float, Float> {
    val totalRemSeconds = (away.gameSecondsRemaining + home.gameSecondsRemaining).coerceAtLeast(0)
    if (totalRemSeconds == 0) {
      return when {
        away.score > home.score -> 1.0f to 0.0f
        home.score > away.score -> 0.0f to 1.0f
        else -> 0.5f to 0.5f
      }
    }
    // Standard deviation scales with sqrt(remaining player-games); ~7.5 pts per full player game
    val remainingPlayerGames = totalRemSeconds / 3600.0
    val sigma = max(3.5, 7.5 * sqrt(remainingPlayerGames))
    val expectedDiff = away.projectedScore - home.projectedScore
    val z = expectedDiff / sigma
    val pAway = (1.0 / (1.0 + exp(-1.65 * z))).toFloat().coerceIn(0.02f, 0.98f)
    return pAway to (1.0f - pAway)
  }

  private data class BestBallMatchupSimResult(
    val awayProjectedScore: Double,
    val homeProjectedScore: Double,
    val awayWinProb: Float,
    val homeWinProb: Float
  )

  private class SplitMix64Gaussian(seedInit: Long) {
    private var state: Long = if (seedInit == 0L) -7046029254386353131L else seedInit
    private var hasSpare = false
    private var spare = 0.0

    private fun nextLong(): Long {
      var z = state + -7046029254386353131L
      state = z
      z = (z xor (z ushr 30)) * -4658895280553007687L
      z = (z xor (z ushr 27)) * -7723592293110705685L
      return z xor (z ushr 31)
    }

    private fun nextUnitDouble(): Double {
      val bits = (nextLong() ushr 11)
      // Strictly in (0, 1) so ln(u1) is always finite
      return ((bits + 1L).toDouble()) / ((1L shl 53) + 2L).toDouble()
    }

    fun nextGaussian(): Double {
      if (hasSpare) {
        hasSpare = false
        return spare
      }
      val u1 = nextUnitDouble()
      val u2 = nextUnitDouble()
      val mag = sqrt(-2.0 * ln(u1))
      val angle = 2.0 * PI * u2
      spare = mag * kotlin.math.sin(angle)
      hasSpare = true
      return mag * cos(angle)
    }
  }

  private fun isDefensiveUnitPosition(posRaw: String?): Boolean {
    val pos = posRaw?.trim().orEmpty()
    return pos.equals("Def", ignoreCase = true) ||
      pos.equals("DST", ignoreCase = true) ||
      pos.equals("D/ST", ignoreCase = true) ||
      pos.equals("ST", ignoreCase = true) ||
      pos.equals("TMDL", ignoreCase = true) ||
      pos.equals("TMLB", ignoreCase = true) ||
      pos.equals("TMDB", ignoreCase = true)
  }

  private fun isTeamOrCoachUnit(
    playerId: String,
    playersDb: Map<String, FantasyPlayer>,
    ajaxPlayers: Map<String, MflAjaxPlayerMeta>
  ): Boolean {
    val fp = playersDb[playerId]
    if (fp != null && (fp.isTeamUnit || fp.isHeadCoach)) return true
    val ajaxPos = (ajaxPlayers[playerId]?.lineupPos?.ifBlank { null }
      ?: ajaxPlayers[playerId]?.rulePos).orEmpty().trim()
    return isDefensiveUnitPosition(ajaxPos) ||
      ajaxPos.equals("Off", ignoreCase = true) ||
      ajaxPos.equals("Coach", ignoreCase = true) ||
      ajaxPos.startsWith("TM", ignoreCase = true)
  }

  private fun isActiveContenderForBestBall(
    p: PlayerLiveScore,
    playersDb: Map<String, FantasyPlayer>,
    hasLeagueProjections: Boolean,
    ajaxPlayers: Map<String, MflAjaxPlayerMeta> = emptyMap(),
    byeTeamsUpper: Set<String> = emptySet()
  ): Boolean {
    if (p.gameSecondsRemaining <= 0) return false
    val teamCode = (ajaxPlayers[p.playerId]?.nflTeam?.ifBlank { null }
      ?: playersDb[p.playerId]?.team?.code)?.uppercase()
    if (teamCode == "FA" || teamCode == "FA*") return false
    if (teamCode != null && teamCode in byeTeamsUpper) return false
    if (hasLeagueProjections && p.preGameProjection <= 0.05 && abs(p.score) <= 0.001) {
      // Never treat live/upcoming team units (Def/ST/TM*/Off/Coach — which cannot be on IR),
      // players with recorded live on-field breakdowns netting to 0.0, or active in-game counting starters as inactive scratches.
      val isUnit = isTeamOrCoachUnit(p.playerId, playersDb, ajaxPlayers)
      val hasLiveStats = p.breakdowns.isNotEmpty()
      val isLiveInGameStarter = p.isStarter && p.gameSecondsRemaining in 1..3599
      if (!isUnit && !hasLiveStats && !isLiveInGameStarter) return false
    }
    return true
  }

  private fun resolveCanonicalPositionKey(
    playerId: String,
    canonicalLimits: Map<String, Pair<Int, Int>>,
    playersDb: Map<String, FantasyPlayer>,
    ajaxPlayers: Map<String, MflAjaxPlayerMeta>
  ): String {
    val ajaxMeta = ajaxPlayers[playerId]
    val rawPos = (ajaxMeta?.lineupPos?.ifBlank { null }
      ?: ajaxMeta?.rulePos?.ifBlank { null }
      ?: playersDb[playerId]?.position.orEmpty()).trim()
    if (rawPos.isEmpty()) return ""
    canonicalLimits.keys.firstOrNull { it.equals(rawPos, ignoreCase = true) }?.let { return it }
    // Consolidated MFL IDP & special-teams group fallback (e.g. DE/DT -> DL, CB/S -> DB)
    val consolidatedGroup = when (rawPos.uppercase()) {
      "DE", "DT", "NT" -> "DL"
      "CB", "S", "FS", "SS" -> "DB"
      "ILB", "OLB", "MLB" -> "LB"
      "K" -> "PK"
      "DEF", "DST", "D/ST" -> "Def"
      else -> null
    }
    if (consolidatedGroup != null) {
      canonicalLimits.keys.firstOrNull { it.equals(consolidatedGroup, ignoreCase = true) }?.let { return it }
    }
    return rawPos
  }

  private fun parseCanonicalLimits(config: LeagueConfig): LinkedHashMap<String, Pair<Int, Int>> {
    val maxSlots = config.starterCount.coerceAtLeast(1)
    val canonicalLimits = LinkedHashMap<String, Pair<Int, Int>>()
    for ((rawPos, rawLimit) in config.positionLimits) {
      val cleanPos = rawPos.trim()
      if (cleanPos.isEmpty()) continue
      canonicalLimits[cleanPos] = parsePositionLimitBounds(rawLimit, maxSlots)
    }
    return canonicalLimits
  }

  private fun analyzeBestBallBubbleAndChasers(
    starters: List<PlayerLiveScore>,
    bench: List<PlayerLiveScore>,
    config: LeagueConfig,
    playersDb: Map<String, FantasyPlayer>,
    hasLeagueProjections: Boolean,
    ajaxPlayers: Map<String, MflAjaxPlayerMeta> = emptyMap(),
    byeTeamsUpper: Set<String> = emptySet(),
    suppressBubbleTags: Boolean = false
  ): Pair<List<PlayerLiveScore>, List<PlayerLiveScore>> {
    val allPlayers = starters + bench
    val boostScore = (starters.maxOfOrNull { it.score } ?: 0.0) + 10_000.0
    val primeDisplacedIds = LinkedHashSet<String>()
    val anyDisplacedIds = LinkedHashSet<String>()

    val updatedBench = bench.map { b ->
      if (!isActiveContenderForBestBall(b, playersDb, hasLeagueProjections, ajaxPlayers, byeTeamsUpper)) {
        b.copy(canCrackOptimal = false, optimalTargetThreshold = null)
      } else {
        val candidatePool = allPlayers.map { p ->
          RawMflPlayerScore(
            playerId = p.playerId,
            score = if (p.playerId == b.playerId) boostScore else p.score,
            isStarter = p.isStarter,
            gameSecondsRemaining = p.gameSecondsRemaining
          )
        }
        val candidateStarterIds = solveBestBallOptimalStarterIds(
          players = candidatePool,
          config = config,
          playersDb = playersDb,
          ajaxPlayers = ajaxPlayers
        )
        if (b.playerId !in candidateStarterIds) {
          b.copy(canCrackOptimal = false, optimalTargetThreshold = null)
        } else {
          val displacedStarter = starters
            .filter { it.playerId !in candidateStarterIds }
            .minByOrNull { it.score }
          val threshold = displacedStarter?.score ?: 0.0
          val expectedFinish = max(b.score, b.livePaceProjection)
          val isPrime = expectedFinish >= (threshold - 3.0)
          if (displacedStarter != null) {
            anyDisplacedIds.add(displacedStarter.playerId)
            if (isPrime) primeDisplacedIds.add(displacedStarter.playerId)
          }
          b.copy(canCrackOptimal = isPrime, optimalTargetThreshold = threshold)
        }
      }
    }

    val bubbleIds = if (suppressBubbleTags) emptySet() else primeDisplacedIds.ifEmpty { anyDisplacedIds }
    val canonicalLimits = parseCanonicalLimits(config)
    fun canonicalPos(playerId: String): String =
      resolveCanonicalPositionKey(playerId, canonicalLimits, playersDb, ajaxPlayers)

    val updatedStarters = starters.map { s ->
      if (s.playerId !in bubbleIds) {
        s.copy(isOptimalBubble = false, bubbleSlotLabel = null)
      } else {
        val cPos = canonicalPos(s.playerId)
        val bounds = canonicalLimits[cPos]
        val samePosStarters = starters
          .filter { canonicalPos(it.playerId).equals(cPos, ignoreCase = true) }
          .sortedWith(compareByDescending<PlayerLiveScore> { it.score }.thenBy { it.playerId })
        val rankInPos = (samePosStarters.indexOfFirst { it.playerId == s.playerId } + 1).coerceAtLeast(1)
        val slotLabel = when {
          bounds == null -> null
          samePosStarters.size > bounds.first && bounds.second > bounds.first && rankInPos > bounds.first -> "FLEX"
          bounds.second == 1 -> cPos.uppercase()
          else -> "${cPos.uppercase()}$rankInPos"
        }
        s.copy(isOptimalBubble = true, bubbleSlotLabel = slotLabel)
      }
    }

    val sortedBench = updatedBench.sortedWith(
      compareByDescending<PlayerLiveScore> { it.canCrackOptimal }
        .thenByDescending { it.optimalTargetThreshold != null }
        .thenByDescending { it.isPlayingNow }
        .then(playerComparator(playersDb))
    )

    return updatedStarters to sortedBench
  }

  private class PreIndexedBestBallTeam(
    val currentScore: Double,
    val fallbackProjected: Double,
    val gameSecondsRemaining: Int,
    val lockedFloor: Double,
    val hasFullLockedLineup: Boolean,
    val isSummaryOnly: Boolean,
    private val teamAdjustment: Double = 0.0,
    private val precision: Int = 2,
    private val effectiveTarget: Int = 0,
    private val hasPositionLimits: Boolean = false,
    private val posMin: IntArray = IntArray(0),
    private val posMax: IntArray = IntArray(0),
    private val playerPosIdx: IntArray = IntArray(0),
    private val baseScores: DoubleArray = DoubleArray(0),
    private val isSimActive: BooleanArray = BooleanArray(0),
    private val remMean: DoubleArray = DoubleArray(0),
    private val remSd: DoubleArray = DoubleArray(0),
    private val maxLoss: DoubleArray = DoubleArray(0),
    private val isFaZero: BooleanArray = BooleanArray(0)
  ) {
    private val n = baseScores.size
    private val simScores = DoubleArray(n)
    private val order = IntArray(n) { it }
    private val selected = BooleanArray(n)
    private val selectedByPos = IntArray(posMin.size)

    fun simulateDraw(rng: SplitMix64Gaussian): Double {
      if (isSummaryOnly) {
        if (gameSecondsRemaining <= 0) return currentScore
        val sd = max(3.5, 7.5 * sqrt(gameSecondsRemaining / 3600.0))
        return roundSimPrecision(fallbackProjected + sd * rng.nextGaussian(), precision)
      }
      if (n == 0 || effectiveTarget <= 0) return currentScore
      if (gameSecondsRemaining <= 0) return currentScore

      for (i in 0 until n) {
        order[i] = i
        selected[i] = false
        simScores[i] = if (!isSimActive[i]) {
          baseScores[i]
        } else {
          // Allow active players (especially sole required Def/QB slots) to lose points from
          // points-allowed deductions or turnovers; position-legal selection below automatically
          // swaps in any finished bench substitute when one exists.
          val added = (remMean[i] + remSd[i] * rng.nextGaussian()).coerceAtLeast(-maxLoss[i])
          roundSimPrecision(baseScores[i] + added, precision)
        }
      }
      // Insertion sort on 15..30 elements: zero allocations, < 150ns
      for (i in 1 until n) {
        val key = order[i]
        var j = i - 1
        while (j >= 0 && comesBefore(key, order[j])) {
          order[j + 1] = order[j]
          j--
        }
        order[j + 1] = key
      }

      var picked = 0
      var sum = 0.0
      if (!hasPositionLimits) {
        for (k in 0 until n) {
          if (picked >= effectiveTarget) break
          sum += simScores[order[k]]
          picked++
        }
        return roundSimPrecision(sum + teamAdjustment, precision)
      }

      for (p in selectedByPos.indices) selectedByPos[p] = 0

      // Pass 1: satisfy position minimums
      for (k in 0 until n) {
        if (picked >= effectiveTarget) break
        val idx = order[k]
        val pIdx = playerPosIdx[idx]
        if (pIdx < 0) continue
        if (selectedByPos[pIdx] < posMin[pIdx]) {
          selected[idx] = true
          selectedByPos[pIdx]++
          sum += simScores[idx]
          picked++
        }
      }

      // Pass 2: fill remaining flex slots up to position maximums
      for (k in 0 until n) {
        if (picked >= effectiveTarget) break
        val idx = order[k]
        if (selected[idx]) continue
        val pIdx = playerPosIdx[idx]
        if (pIdx < 0) continue
        if (selectedByPos[pIdx] < posMax[pIdx]) {
          selected[idx] = true
          selectedByPos[pIdx]++
          sum += simScores[idx]
          picked++
        }
      }

      return roundSimPrecision(sum + teamAdjustment, precision)
    }

    private fun comesBefore(a: Int, b: Int): Boolean {
      val aFa = isFaZero[a] && abs(simScores[a]) <= 1e-4
      val bFa = isFaZero[b] && abs(simScores[b]) <= 1e-4
      if (aFa != bFa) return !aFa
      val diff = simScores[a] - simScores[b]
      if (abs(diff) > 1e-6) return diff > 0.0
      return a < b
    }
  }

  private fun roundSimPrecision(value: Double, precision: Int): Double {
    val clamped = precision.coerceIn(0, 4)
    val factor = 10.0.pow(clamped)
    return round((value + 1e-8) * factor) / factor
  }

  private fun buildPreIndexedBestBallTeam(
    side: FranchiseMatchupSide,
    config: LeagueConfig,
    playersDb: Map<String, FantasyPlayer>,
    hasLeagueProjections: Boolean,
    ajaxPlayers: Map<String, MflAjaxPlayerMeta> = emptyMap(),
    byeTeams: Set<String> = emptySet()
  ): PreIndexedBestBallTeam {
    val allPlayers = side.starters + side.bench
    if (allPlayers.isEmpty()) {
      return PreIndexedBestBallTeam(
        currentScore = side.score,
        fallbackProjected = side.projectedScore,
        gameSecondsRemaining = side.gameSecondsRemaining,
        lockedFloor = if (side.gameSecondsRemaining > 0) 0.0 else side.score,
        hasFullLockedLineup = side.gameSecondsRemaining <= 0,
        isSummaryOnly = true,
        precision = config.precision
      )
    }

    val byeTeamsUpper = byeTeams.mapTo(HashSet()) { it.uppercase() }
    val teamAdjustment = side.score - side.starters.sumOf { it.score }
    val lockedRawPlayers = allPlayers
      .filter { it.gameSecondsRemaining <= 0 }
      .map { RawMflPlayerScore(it.playerId, it.score, it.isStarter, 0) }
    val lockedIds = solveBestBallOptimalStarterIds(lockedRawPlayers, config, playersDb, ajaxPlayers, byeTeamsUpper)
    val lockedFloor = if (lockedIds.isEmpty() && allPlayers.any { it.gameSecondsRemaining > 0 }) {
      teamAdjustment
    } else {
      roundSimPrecision(
        lockedRawPlayers.filter { it.playerId in lockedIds }.sumOf { it.score } + teamAdjustment,
        config.precision
      )
    }

    val canonicalLimits = parseCanonicalLimits(config)
    val maxSlots = config.starterCount.coerceAtLeast(1)
    val posKeys = canonicalLimits.keys.toList()
    val n = allPlayers.size
    val rawPosIndices = IntArray(n) { idx ->
      if (canonicalLimits.isEmpty()) {
        0
      } else {
        val cPos = resolveCanonicalPositionKey(allPlayers[idx].playerId, canonicalLimits, playersDb, ajaxPlayers)
        posKeys.indexOfFirst { it.equals(cPos, ignoreCase = true) }
      }
    }
    // Cold-boot resilience: if playersDb has not hydrated player positions yet (0 matched positions),
    // gracefully fall back to unconstrained top-N optimal selection rather than excluding all players.
    val hasLimits = canonicalLimits.isNotEmpty() && rawPosIndices.any { it >= 0 }
    val posMin = if (hasLimits) IntArray(posKeys.size) { canonicalLimits[posKeys[it]]!!.first } else IntArray(0)
    val posMax = if (hasLimits) IntArray(posKeys.size) { canonicalLimits[posKeys[it]]!!.second } else IntArray(0)

    val playerPosIdx = IntArray(n)
    val rosterCountsByPos = IntArray(posKeys.size)
    val lockedCountsByPos = IntArray(posKeys.size)
    val baseScores = DoubleArray(n)
    val isSimActive = BooleanArray(n)
    val remMean = DoubleArray(n)
    val remSd = DoubleArray(n)
    val maxLoss = DoubleArray(n)
    val isFaZero = BooleanArray(n)

    for (i in 0 until n) {
      val p = allPlayers[i]
      val pIdx = if (hasLimits) rawPosIndices[i] else 0
      playerPosIdx[i] = pIdx
      if (hasLimits && pIdx >= 0) {
        rosterCountsByPos[pIdx]++
        if (p.playerId in lockedIds) {
          lockedCountsByPos[pIdx]++
        }
      }
      val teamCode = (ajaxPlayers[p.playerId]?.nflTeam?.ifBlank { null }
        ?: playersDb[p.playerId]?.team?.code)?.uppercase()
      isFaZero[i] = teamCode == "FA" || teamCode == "FA*" || (teamCode != null && teamCode in byeTeamsUpper && p.gameSecondsRemaining <= 0)
      baseScores[i] = p.score
      val active = isActiveContenderForBestBall(p, playersDb, hasLeagueProjections, ajaxPlayers, byeTeamsUpper) && (!hasLimits || pIdx >= 0)
      isSimActive[i] = active
      val remFrac = (p.gameSecondsRemaining.coerceIn(0, 3600) / 3600.0)
      val cPos = if (hasLimits && pIdx >= 0) posKeys[pIdx] else playersDb[p.playerId]?.position.orEmpty()
      val isDefenseUnit = playersDb[p.playerId]?.isDefensiveTeamUnit == true || isDefensiveUnitPosition(cPos)
      val remainingExpectation = if (isDefenseUnit && p.gameSecondsRemaining in 1..3599) {
        // In-progress MFL defenses already include upfront Points-Allowed tier points in p.score:
        // early shutout bonuses drift down, while already-surrendered PA tiers cannot be un-scored (only sacks/turnovers remain).
        val targetDefProj = if (p.preGameProjection > 0.05) p.preGameProjection else 5.5
        if (p.score >= targetDefProj) {
          (targetDefProj - p.score) * remFrac * 0.5
        } else {
          3.2 * remFrac
        }
      } else {
        max(0.0, p.livePaceProjection - p.score)
      }
      val fullGameEquiv = if (remFrac > 0.01) max(0.0, p.livePaceProjection - p.score) / remFrac else p.preGameProjection
      val baseSd = if (isDefenseUnit) max(4.5, 0.65 * fullGameEquiv) else max(3.0, 0.62 * fullGameEquiv)
      remMean[i] = if (active) remainingExpectation else 0.0
      remSd[i] = if (active) baseSd * sqrt(remFrac) else 0.0
      maxLoss[i] = if (!active) {
        0.0
      } else if (isDefenseUnit) {
        max(4.0, 14.0 * remFrac)
      } else {
        max(2.0, 4.5 * sqrt(remFrac))
      }
    }

    var effectiveTarget = maxSlots
    if (hasLimits) {
      for (pIdx in posKeys.indices) {
        if (posMin[pIdx] > rosterCountsByPos[pIdx]) {
          effectiveTarget -= (posMin[pIdx] - rosterCountsByPos[pIdx])
        }
      }
    }
    effectiveTarget = effectiveTarget.coerceIn(0, n)

    // A team's lockedFloor is only a true unbreakable floor if every counting slot and every
    // roster-fillable position minimum is already satisfied by Final (gameSecondsRemaining <= 0) players;
    // otherwise an unfilled required slot (e.g. sole MNF Def/QB) can still score negative points.
    val allRequiredMinsLocked = !hasLimits || posKeys.indices.all { pIdx ->
      lockedCountsByPos[pIdx] >= minOf(posMin[pIdx], rosterCountsByPos[pIdx])
    }
    val hasFullLockedLineup = effectiveTarget > 0 && lockedIds.size >= effectiveTarget && allRequiredMinsLocked

    return PreIndexedBestBallTeam(
      currentScore = side.score,
      fallbackProjected = side.projectedScore,
      gameSecondsRemaining = side.gameSecondsRemaining,
      lockedFloor = lockedFloor,
      hasFullLockedLineup = hasFullLockedLineup,
      isSummaryOnly = false,
      teamAdjustment = teamAdjustment,
      precision = config.precision,
      effectiveTarget = effectiveTarget,
      hasPositionLimits = hasLimits,
      posMin = posMin,
      posMax = posMax,
      playerPosIdx = playerPosIdx,
      baseScores = baseScores,
      isSimActive = isSimActive,
      remMean = remMean,
      remSd = remSd,
      maxLoss = maxLoss,
      isFaZero = isFaZero
    )
  }

  private fun computeDeterministicBestBallSeed(
    config: LeagueConfig,
    week: Int,
    away: FranchiseMatchupSide,
    home: FranchiseMatchupSide
  ): Long {
    var h = 1125899906842597L
    fun mixString(s: String) {
      for (ch in s) h = 31L * h + ch.code.toLong()
    }
    mixString(config.leagueId)
    h = 31L * h + week.toLong()
    for (side in listOf(away, home)) {
      mixString(side.franchiseId)
      h = 31L * h + round(side.score * 100.0).toLong()
      for (p in (side.starters + side.bench)) {
        mixString(p.playerId)
        h = 31L * h + round(p.score * 100.0).toLong()
        h = 31L * h + (p.gameSecondsRemaining / 60).toLong()
      }
    }
    return h
  }

  private fun simulateBestBallMatchup(
    config: LeagueConfig,
    week: Int,
    away: FranchiseMatchupSide,
    home: FranchiseMatchupSide,
    playersDb: Map<String, FantasyPlayer>,
    hasLeagueProjections: Boolean,
    ajaxPlayers: Map<String, MflAjaxPlayerMeta> = emptyMap(),
    byeTeams: Set<String> = emptySet()
  ): BestBallMatchupSimResult {
    if (away.gameSecondsRemaining <= 0 && home.gameSecondsRemaining <= 0) {
      val (pAway, pHome) = when {
        away.score > home.score + 1e-6 -> 1.0f to 0.0f
        home.score > away.score + 1e-6 -> 0.0f to 1.0f
        else -> 0.5f to 0.5f
      }
      return BestBallMatchupSimResult(
        awayProjectedScore = away.score,
        homeProjectedScore = home.score,
        awayWinProb = pAway,
        homeWinProb = pHome
      )
    }

    val awaySim = buildPreIndexedBestBallTeam(away, config, playersDb, hasLeagueProjections, ajaxPlayers, byeTeams)
    val homeSim = buildPreIndexedBestBallTeam(home, config, playersDb, hasLeagueProjections, ajaxPlayers, byeTeams)
    val rng = SplitMix64Gaussian(computeDeterministicBestBallSeed(config, week, away, home))
    val trials = 400
    var awayTotalSum = 0.0
    var homeTotalSum = 0.0
    var awayWins = 0
    var ties = 0

    for (t in 0 until trials) {
      val aScore = awaySim.simulateDraw(rng)
      val hScore = homeSim.simulateDraw(rng)
      awayTotalSum += aScore
      homeTotalSum += hScore
      when {
        aScore > hScore + 1e-6 -> awayWins++
        abs(aScore - hScore) <= 1e-6 -> ties++
      }
    }

    val awayProj = if (awaySim.hasFullLockedLineup) {
      max(awaySim.lockedFloor, awayTotalSum / trials.toDouble())
    } else {
      awayTotalSum / trials.toDouble()
    }
    val homeProj = if (homeSim.hasFullLockedLineup) {
      max(homeSim.lockedFloor, homeTotalSum / trials.toDouble())
    } else {
      homeTotalSum / trials.toDouble()
    }

    val awayHasUpside = away.gameSecondsRemaining > 0
    val homeHasUpside = home.gameSecondsRemaining > 0
    val awayEliminated = !awayHasUpside &&
      homeSim.hasFullLockedLineup &&
      awayWins == 0 &&
      ties == 0 &&
      away.score < minOf(home.score, homeSim.lockedFloor) - 1e-6
    val homeEliminated = !homeHasUpside &&
      awaySim.hasFullLockedLineup &&
      awayWins == trials &&
      ties == 0 &&
      home.score < minOf(away.score, awaySim.lockedFloor) - 1e-6

    val (pAway, pHome) = when {
      awayEliminated -> 0.0f to 1.0f
      homeEliminated -> 1.0f to 0.0f
      else -> {
        val rawPAway = ((awayWins + 0.5 * ties) / trials.toDouble()).toFloat()
        val clamped = rawPAway.coerceIn(0.01f, 0.99f)
        clamped to (1.0f - clamped)
      }
    }

    return BestBallMatchupSimResult(
      awayProjectedScore = awayProj,
      homeProjectedScore = homeProj,
      awayWinProb = pAway,
      homeWinProb = pHome
    )
  }

  private fun defaultPositionProjection(position: String?): Double = when (position?.uppercase()) {
    "QB" -> 18.5
    "RB" -> 12.0
    "WR" -> 11.5
    "TE" -> 8.5
    "PK" -> 8.0
    "DEF", "ST" -> 7.5
    else -> 7.0
  }

  private fun playerComparator(playersDb: Map<String, FantasyPlayer>): Comparator<PlayerLiveScore> =
    compareBy<PlayerLiveScore> { p ->
      val pos = playersDb[p.playerId]?.position.orEmpty()
      val idx = positionOrder.indexOfFirst { it.equals(pos, ignoreCase = true) }
      if (idx == -1) positionOrder.size else idx
    }.thenByDescending { it.score }

  /**
   * Computes MFL's exact Best Ball (`bestLineup = Yes`) optimal counting starter IDs
   * against live player scores while enforcing `config.positionLimits` (`min..max`, e.g. `QB 1-2`,
   * `RB 2-4`, `WR 2-4`, `TE 1-3`, `Def 1`) and `config.starterCount`.
   * Breaks score ties deterministically by preserving MFL's existing `isStarter` flag first,
   * then remaining game seconds, then player ID.
   */
  fun solveBestBallOptimalStarterIds(
    players: List<RawMflPlayerScore>,
    config: LeagueConfig,
    playersDb: Map<String, FantasyPlayer>,
    ajaxPlayers: Map<String, MflAjaxPlayerMeta> = emptyMap(),
    byeTeams: Set<String> = emptySet()
  ): Set<String> {
    if (players.isEmpty()) return emptySet()
    val maxSlots = config.starterCount.coerceAtLeast(1)
    if (config.positionLimits.isEmpty()) {
      return players
        .sortedWith(
          compareByDescending<RawMflPlayerScore> { kotlin.math.round(it.score * 10_000.0) }
            .thenByDescending { it.isStarter }
            .thenByDescending { it.gameSecondsRemaining }
            .thenBy { it.playerId }
        )
        .take(maxSlots)
        .mapTo(LinkedHashSet()) { it.playerId }
    }

    val canonicalLimits = LinkedHashMap<String, Pair<Int, Int>>()
    for ((rawPos, rawLimit) in config.positionLimits) {
      val cleanPos = rawPos.trim()
      if (cleanPos.isEmpty()) continue
      val bounds = parsePositionLimitBounds(rawLimit, maxSlots)
      canonicalLimits[cleanPos] = bounds
    }
    if (canonicalLimits.isEmpty()) {
      return players.filter { it.isStarter }.mapTo(LinkedHashSet()) { it.playerId }
    }

    fun canonicalPosFor(playerId: String): String =
      resolveCanonicalPositionKey(playerId, canonicalLimits, playersDb, ajaxPlayers)

    if (players.none { canonicalPosFor(it.playerId) in canonicalLimits }) {
      // Cold-boot resilience when playersDb has not hydrated player metadata yet
      return players
        .sortedWith(
          compareByDescending<RawMflPlayerScore> { kotlin.math.round(it.score * 10_000.0) }
            .thenByDescending { it.isStarter }
            .thenByDescending { it.gameSecondsRemaining }
            .thenBy { it.playerId }
        )
        .take(maxSlots)
        .mapTo(LinkedHashSet()) { it.playerId }
    }

    fun isFreeAgentOrByeZero(p: RawMflPlayerScore): Boolean {
      if (kotlin.math.abs(p.score) > 0.0001) return false
      val team = (ajaxPlayers[p.playerId]?.nflTeam?.ifBlank { null }
        ?: playersDb[p.playerId]?.team?.code)?.uppercase()
      return team == "FA" || team == "FA*" || (team != null && team in byeTeams)
    }

    val sorted = players.sortedWith(
      compareBy<RawMflPlayerScore> { isFreeAgentOrByeZero(it) }
        .thenByDescending { kotlin.math.round(it.score * 10_000.0) }
        .thenByDescending { it.isStarter }
        .thenByDescending { it.gameSecondsRemaining }
        .thenBy { it.playerId }
    )

    val rosterCountsByPos = HashMap<String, Int>()
    for (p in sorted) {
      val pos = canonicalPosFor(p.playerId)
      rosterCountsByPos[pos] = (rosterCountsByPos[pos] ?: 0) + 1
    }

    var effectiveTarget = maxSlots
    for ((pos, minMax) in canonicalLimits) {
      val available = rosterCountsByPos[pos] ?: 0
      if (minMax.first > available) {
        effectiveTarget -= (minMax.first - available)
      }
    }
    effectiveTarget = effectiveTarget.coerceAtLeast(0)

    val selectedIds = LinkedHashSet<String>(effectiveTarget)
    val selectedByPos = HashMap<String, Int>()

    // Pass 1: satisfy minimum starter count for every required position
    for (p in sorted) {
      if (selectedIds.size >= effectiveTarget) break
      val pos = canonicalPosFor(p.playerId)
      val bounds = canonicalLimits[pos] ?: continue
      val have = selectedByPos[pos] ?: 0
      if (have < bounds.first) {
        selectedIds.add(p.playerId)
        selectedByPos[pos] = have + 1
      }
    }

    // Pass 2: fill remaining flex slots with highest scorers up to each position's max limit
    for (p in sorted) {
      if (selectedIds.size >= effectiveTarget) break
      if (p.playerId in selectedIds) continue
      val pos = canonicalPosFor(p.playerId)
      val bounds = canonicalLimits[pos] ?: continue
      val have = selectedByPos[pos] ?: 0
      if (have < bounds.second) {
        selectedIds.add(p.playerId)
        selectedByPos[pos] = have + 1
      }
    }

    return selectedIds
  }

  private fun parsePositionLimitBounds(limitStr: String, fallbackMax: Int): Pair<Int, Int> {
    val clean = limitStr.trim()
    if ('-' in clean) {
      val parts = clean.split('-', limit = 2)
      val min = parts[0].trim().toIntOrNull()?.coerceAtLeast(0) ?: 0
      val max = parts[1].trim().toIntOrNull()?.coerceAtLeast(min) ?: fallbackMax
      return min to max
    }
    val exact = clean.toIntOrNull()?.coerceAtLeast(0) ?: 0
    return exact to exact
  }

  /**
   * Builds a unified Cross-League Player Exposure map across ALL active leagues,
   * identifying `MINE`, `OPPONENT`, and `CONFLICT` (starting for me in League A, against me in League B!).
   */
  fun buildCrossLeagueExposure(
    snapshots: Collection<LeagueLiveSnapshot>,
    playersDb: Map<String, FantasyPlayer>
  ): Map<String, PlayerCrossLeagueExposure> {
    val myLeaguesByPlayer = HashMap<String, MutableSet<String>>()
    val oppLeaguesByPlayer = HashMap<String, MutableSet<String>>()
    val bestBallContenderIds = HashSet<String>()

    for (snap in snapshots) {
      if (!snap.config.includeInAnnouncements) continue
      val myId = snap.config.franchiseId
      val includeRoster = snap.config.isBestBall && snap.config.bestBallTrackFullRoster
      for (m in snap.matchups) {
        if (!m.involvesMyFranchise) continue
        for (side in m.franchises) {
          val pool = if (includeRoster) (side.starters + side.bench) else side.starters
          val isMine = side.franchiseId == myId
          for (ps in pool) {
            if (isMine) {
              myLeaguesByPlayer.getOrPut(ps.playerId) { LinkedHashSet() }.add(snap.config.leagueName)
              if (!ps.isStarter && snap.config.isBestBall) bestBallContenderIds.add(ps.playerId)
            } else {
              // For opponents in Best Ball, track starters + live optimal contenders so noise stays smart
              if (ps.isStarter || ps.canCrackOptimal) {
                oppLeaguesByPlayer.getOrPut(ps.playerId) { LinkedHashSet() }.add(snap.config.leagueName)
              }
            }
          }
        }
      }
    }

    val allIds = myLeaguesByPlayer.keys + oppLeaguesByPlayer.keys
    val result = HashMap<String, PlayerCrossLeagueExposure>(allIds.size)
    for (pid in allIds) {
      val player = playersDb[pid] ?: continue
      val mine = myLeaguesByPlayer[pid]?.toList().orEmpty()
      val opp = oppLeaguesByPlayer[pid]?.toList().orEmpty()
      val role = when {
        mine.isNotEmpty() && opp.isNotEmpty() -> ExposureRole.CONFLICT
        mine.isNotEmpty() -> ExposureRole.MINE
        else -> ExposureRole.OPPONENT
      }
      result[pid] = PlayerCrossLeagueExposure(
        player = player,
        role = role,
        myLeagueNames = mine,
        opponentLeagueNames = opp,
        isBestBallBenchContender = pid in bestBallContenderIds && mine.size == 1
      )
    }
    return result
  }

  /**
   * Evaluates which tracked fantasy players were involved in a [GameEvent] and whether
   * the event passes the user's [AnnouncementScope].
   */
  fun findInvolvedExposures(
    event: GameEvent,
    exposures: Map<String, PlayerCrossLeagueExposure>,
    playersDb: Map<String, FantasyPlayer> = emptyMap()
  ): List<PlayerCrossLeagueExposure> {
    if (event.kind == GameEventKind.FANTASY_LEAD_CHANGE) return emptyList()
    val play = event.play ?: return emptyList()
    val gameTeams = event.game.teams.toSet()
    val evTeam = event.team

    var cleanPlayText = play.text.replace(injuryClauseRegex, " ").replace(centerHolderRegex, " ")
    var cleanRawText = play.rawPlayText.replace(injuryClauseRegex, " ").replace(centerHolderRegex, " ")
    if (event.kind == GameEventKind.TOUCHDOWN) {
      cleanPlayText = cleanPlayText.replace(patKickParenRegex, " ")
      cleanRawText = cleanRawText.replace(extraPointClauseRegex, " ")
    }
    val sanitizedText = "$cleanPlayText $cleanRawText"
    val isDefensiveOrReturnEvent = when (event.kind) {
      GameEventKind.SACK,
      GameEventKind.INTERCEPTION,
      GameEventKind.FUMBLE_LOST,
      GameEventKind.SAFETY,
      GameEventKind.FOURTH_DOWN_STOP -> true
      GameEventKind.TOUCHDOWN,
      GameEventKind.OTHER_SCORE ->
        (evTeam != null && play.offenseTeamId != null && play.offenseTeamId != evTeam.espnId) || play.isTurnover
      else -> false
    }
    val victimSearchText = if (event.kind == GameEventKind.SACK || event.kind == GameEventKind.SAFETY) {
      "$cleanPlayText ${cleanRawText.replace(parenClauseRegex, " ")}"
    } else {
      sanitizedText
    }.replace(intendedForRegex, " ")

    return exposures.values.filter { exp ->
      val p = exp.player
      if (p.team !in gameTeams) return@filter false
      if (p.isDefensiveTeamUnit) {
        if (evTeam == null || evTeam.team != p.team) return@filter false
        when (event.kind) {
          GameEventKind.SACK,
          GameEventKind.INTERCEPTION,
          GameEventKind.FUMBLE_LOST,
          GameEventKind.SAFETY,
          GameEventKind.FOURTH_DOWN_STOP -> true
          GameEventKind.TOUCHDOWN,
          GameEventKind.OTHER_SCORE ->
            (play.offenseTeamId != null && play.offenseTeamId != evTeam.espnId) || play.isTurnover
          else -> false
        }
      } else if (p.isOffensiveTeamUnit) {
        if (evTeam == null || evTeam.team != p.team) return@filter false
        val isTeamOffensePlay = play.offenseTeamId == null || play.offenseTeamId == evTeam.espnId
        val posCode = p.position.trim().uppercase()
        when (posCode) {
          "TMPN" -> false
          "TMPK" -> isTeamOffensePlay && (
            event.kind == GameEventKind.FIELD_GOAL || (
              event.kind == GameEventKind.TRY_FAILED &&
                !sanitizedText.contains("two-point", ignoreCase = true) &&
                !sanitizedText.contains("2-point", ignoreCase = true)
              )
            )
          "OFF" -> isTeamOffensePlay && (
            event.kind == GameEventKind.TOUCHDOWN ||
              event.kind == GameEventKind.TWO_POINT_GOOD ||
              event.kind == GameEventKind.BIG_PLAY ||
              event.kind == GameEventKind.FIRST_DOWN
            )
          "TMQB", "TMRB", "TMWR", "TMTE" -> {
            val isOffensiveSkillEvent = isTeamOffensePlay && (
              event.kind == GameEventKind.TOUCHDOWN ||
                event.kind == GameEventKind.TWO_POINT_GOOD ||
                event.kind == GameEventKind.BIG_PLAY ||
                event.kind == GameEventKind.FIRST_DOWN
              )
            if (!isOffensiveSkillEvent) {
              false
            } else {
              val targetPos = posCode.removePrefix("TM")
              val candidates = playersDb.values.filter {
                it.team == p.team && it.position.equals(targetPos, ignoreCase = true)
              }
              if (candidates.isNotEmpty()) {
                candidates.any { candidate -> playerMatchesText(candidate, sanitizedText) }
              } else {
                when (targetPos) {
                  "QB" -> sanitizedText.contains("pass", ignoreCase = true) ||
                    sanitizedText.contains("scramble", ignoreCase = true) ||
                    sanitizedText.contains("sneak", ignoreCase = true)
                  else -> false
                }
              }
            }
          }
          else -> false
        }
      } else {
        if (!isDefensiveOrReturnEvent) {
          if (evTeam != null && p.team != evTeam.team) return@filter false
          if (
            p.isDefensiveSide &&
            (
              event.kind == GameEventKind.BIG_PLAY ||
                event.kind == GameEventKind.FIRST_DOWN ||
                event.kind == GameEventKind.FIELD_GOAL ||
                event.kind == GameEventKind.TRY_FAILED
              )
          ) {
            return@filter false
          }
          playerMatchesText(p, sanitizedText)
        } else if (evTeam != null && p.team == evTeam.team) {
          playerMatchesText(p, sanitizedText)
        } else {
          if (p.isDefensiveSide) return@filter false
          playerMatchesText(p, victimSearchText)
        }
      }
    }
  }

  /**
   * Formats clear, player-named fantasy context distinguishing the play's credited side
   * (e.g., scoring offense or sacking defense) from an opposing offensive victim
   * (e.g., a sacked QB, intercepted passer, or ball-carrier tackled for a safety).
   */
  fun formatFantasyContextSuffix(
    event: GameEvent,
    involved: List<PlayerCrossLeagueExposure>
  ): String? {
    if (involved.isEmpty() || event.kind == GameEventKind.FANTASY_LEAD_CHANGE) return null
    val evTeam = event.team
    val (credited, victims) = involved.partition { exp ->
      evTeam == null || exp.player.team == evTeam.team
    }
    val clauses = ArrayList<String>(2)

    if (credited.isNotEmpty()) {
      val names = credited.map { it.player.displayName }.distinct().take(2).joinToString(" and ")
      val credConflict = credited.any { it.role == ExposureRole.CONFLICT } ||
        (credited.any { it.role == ExposureRole.MINE } && credited.any { it.role == ExposureRole.OPPONENT })
      val myLeagues = credited.flatMap { it.myLeagueNames }.distinct()
      val oppLeagues = credited.flatMap { it.opponentLeagueNames }.distinct()
      val credClause = when {
        credConflict && myLeagues.isNotEmpty() && oppLeagues.isNotEmpty() ->
          "Conflict play on $names: starting for you in ${myLeagues.first()}, and against you in ${oppLeagues.first()}."
        myLeagues.isNotEmpty() ->
          "For your lineup — $names in ${myLeagues.joinToString(" and ")}."
        oppLeagues.isNotEmpty() ->
          "Against you — $names in ${oppLeagues.joinToString(" and ")}."
        else -> null
      }
      if (credClause != null) clauses.add(credClause)
    }

    for (v in victims.take(2)) {
      val name = v.player.displayName
      val victimClause = when {
        v.role == ExposureRole.CONFLICT && v.myLeagueNames.isNotEmpty() && v.opponentLeagueNames.isNotEmpty() ->
          "Conflict starter $name: against yours in ${v.myLeagueNames.first()}, hurts opponent's in ${v.opponentLeagueNames.first()}."
        v.myLeagueNames.isNotEmpty() ->
          "Against your starter $name in ${v.myLeagueNames.joinToString(" and ")}."
        v.opponentLeagueNames.isNotEmpty() ->
          "Hurts opponent's $name in ${v.opponentLeagueNames.joinToString(" and ")}."
        else -> null
      }
      if (victimClause != null) clauses.add(victimClause)
    }

    return clauses.joinToString(" ").takeIf { it.isNotBlank() }
  }

  private fun playerMatchesText(player: FantasyPlayer, searchText: String): Boolean {
    return searchText.contains(player.displayName, ignoreCase = true) ||
      (player.abbreviatedEspnName != null && searchText.contains(player.abbreviatedEspnName!!, ignoreCase = true)) ||
      (
        player.abbreviatedEspnNameWithoutSuffix != null &&
          searchText.contains(player.abbreviatedEspnNameWithoutSuffix!!, ignoreCase = true)
        )
  }

  fun isEventRelevantForScope(
    event: GameEvent,
    scope: AnnouncementScope,
    exposures: Map<String, PlayerCrossLeagueExposure>,
    involved: List<PlayerCrossLeagueExposure>
  ): Boolean {
    if (event.kind == GameEventKind.FANTASY_LEAD_CHANGE) return true
    if (exposures.isEmpty()) return true // NFL Live Only mode -> announce all NFL games!
    return when (scope) {
      AnnouncementScope.ALL_NFL -> true
      AnnouncementScope.MY_GAMES -> {
        val activeTeams = exposures.values.map { it.player.team }.toSet()
        event.game.teams.any { it in activeTeams }
      }
      AnnouncementScope.MY_PLAYERS -> involved.isNotEmpty()
    }
  }
}
