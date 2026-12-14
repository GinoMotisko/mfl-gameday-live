package com.mflgameday.live.data

import com.mflgameday.live.engine.BestBallAndPaceCalculator
import com.mflgameday.live.model.FantasyPlayer
import com.mflgameday.live.model.LeagueConfig
import com.mflgameday.live.model.ScoringBreakdownLine
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.round

enum class MflStatSource {
  PLAYER,
  TEAM,
  OPP_TEAM
}

data class MflAjaxPlayerMeta(
  val id: String,
  val pos: String,
  val nflTeam: String,
  val rulePos: String,
  val lineupPos: String = rulePos
)

data class MflCompiledScoringRule(
  val stat: String,
  val source: MflStatSource,
  val defaultZeroWhenMissing: Boolean,
  val lower: Double,
  val upper: Double,
  val formula: String,
  val bonus: String
)

data class MflPositionRuleBlock(
  val posRegex: Regex?,
  val exactPositions: Set<String>,
  val rules: List<MflCompiledScoringRule>
) {
  fun matches(position: String): Boolean {
    if (position.isBlank()) return false
    if (posRegex != null && posRegex.containsMatchIn(position)) return true
    return exactPositions.any { it.equals(position, ignoreCase = false) } ||
      exactPositions.any { it.equals(position, ignoreCase = true) }
  }
}

data class MflAjaxLeagueRules(
  val xmlBaseUrl: String?,
  val usesIdps: Boolean,
  val catDesc: Map<String, String>,
  val listCats: Set<String>,
  val teamPositions: Set<String>,
  val players: Map<String, MflAjaxPlayerMeta>,
  val nflGameOpponents: Map<String, String>,
  val nflGameStatuses: Map<String, String>,
  val ruleBlocks: List<MflPositionRuleBlock>,
  val nflGameKickoffSecs: Map<String, Long> = emptyMap(),
  val precision: Int? = null,
  val isBestLineup: Boolean = false,
  val numStarters: Int? = null,
  val minPosLimits: Map<String, Int> = emptyMap(),
  val maxPosLimits: Map<String, Int> = emptyMap(),
  val homeFieldAdvantages: Map<String, Double> = emptyMap(),
  val franchiseAdjustments: Map<String, Double> = emptyMap(),
  val fetchedAtMs: Long = System.currentTimeMillis()
)

data class MflLiveWeekStats(
  val playerStats: Map<String, Map<String, String>>,
  val teamStats: Map<String, Map<String, String>>,
  val lastUpdateEpochSecs: Long? = null
)

data class LiveMatchupReconciliation(
  val breakdowns: Map<String, List<ScoringBreakdownLine>>,
  val matchups: List<RawMflMatchup>,
  val hasLaggingCachedStats: Boolean = false,
  val effectiveConfig: LeagueConfig? = null,
  val ajaxPlayers: Map<String, MflAjaxPlayerMeta> = emptyMap(),
  val byeTeams: Set<String> = emptySet()
)

/**
 * Evaluates MFL's `ajax_ls` compiled `score_player(pid,ppos)` league rules against MFL's
 * global `live_stats_<week>.txt` feed so player totals, per-category breakdowns, game clocks,
 * Best Ball optimal starters, and franchise scores reconcile into a single consistent source
 * of truth even when MFL's legacy `export?TYPE=liveScoring` lags or drops active games mid-write.
 */
object MflLiveStatsBreakdownCalculator {
  private val xmlBaseRegex = Regex("""xmlBaseURL\s*=\s*['"]([^'"]+)['"]""")
  private val usesIdpsRegex = Regex("""ls_uses_idps\s*=\s*(\d+)""")
  private val precisionRegex = Regex("""var\s+precision\s*=\s*(\d+)""")
  private val bestLineupRegex = Regex("""ls_best_lineup\s*=\s*(\d+)""")
  private val numStartersRegex = Regex("""ls_num_starters\s*=\s*(\d+)""")
  private val minPosRegex = Regex("""ls_min_pos\[\s*['"]([^'"]+)['"]\s*\]\s*=\s*(\d+)""")
  private val maxPosRegex = Regex("""ls_max_pos\[\s*['"]([^'"]+)['"]\s*\]\s*=\s*(\d+)""")
  private val hfaRegex = Regex("""ls_hfa\[\s*['"]([^'"]+)['"]\s*\]\s*=\s*(-?[0-9.]+)""")
  private val adjustObjRegex = Regex("""ls_adjust\[\s*['"]([^'"]+)['"]\s*\]\s*=\s*\{[^}]*?\bvalue\s*:\s*(-?[0-9.]+)""")
  private val catEntryRegex = Regex("""['"]([^'"]+)['"]\s*:\s*['"]([^'"]*)['"]""")
  private val listEntryRegex = Regex("""['"]([^'"]+)['"]\s*:\s*1""")
  private val teamPosEntryRegex = Regex("""([A-Za-z0-9_]+)\s*:\s*1""")
  private val lsPlayerRegex = Regex(
    """ls_player\[\s*['"]([^'"]+)['"]\s*\]\s*=\s*new\s+LSPlayer\(\s*['"]([^'"]+)['"]\s*,\s*(['"]).*?\3\s*,\s*['"]([^'"]*)['"]\s*,\s*['"]([^'"]*)['"]\s*,\s*['"]([^'"]*)['"]"""
  )
  private val gameOppRegex = Regex("""ls_nfl_games\[\s*['"]([A-Za-z0-9]+)['"]\s*\]\.opp\s*=\s*['"]([A-Za-z0-9]+)['"]""")
  private val gameStatusRegex = Regex("""ls_nfl_games\[\s*['"]([A-Za-z0-9]+)['"]\s*\]\.status\s*=\s*['"]([A-Za-z0-9]+)['"]""")
  private val gameTimeRegex = Regex("""ls_nfl_games\[\s*['"]([A-Za-z0-9]+)['"]\s*\]\.time\s*=\s*(\d+)""")
  private val posRegexCond = Regex("""/([^/]+)/([i]*)\.test\(\s*ppos\s*\)""")
  private val posEqualsCond = Regex("""ppos\s*==\s*['"]([^'"]+)['"]""")
  private val valAssignRegex = Regex("""ls_(t)?stats\[\s*(pid|opp)\s*\]\[\s*['"]([^'"]+)['"]\s*\]""")
  private val valZeroDefaultRegex = Regex("""val\s*==\s*undefined\s*\)\s*\{\s*val\s*=\s*['"]0['"]""")
  private val lsGetPointsRegex = Regex(
    """ls_get_points\(\s*['"]([^'"]+)['"]\s*,\s*val\s*,\s*['"]([^'"]*)['"]\s*,\s*['"]([^'"]*)['"]\s*,\s*['"]([^'"]*)['"]\s*,\s*['"]([^'"]*)['"]\s*\)"""
  )

  fun parseAjaxLeagueRules(html: String): MflAjaxLeagueRules {
    val xmlBase = xmlBaseRegex.find(html)?.groupValues?.get(1)?.trim()
    val usesIdps = usesIdpsRegex.find(html)?.groupValues?.get(1)?.toIntOrNull() == 1
    val precision = precisionRegex.find(html)?.groupValues?.get(1)?.toIntOrNull()
    val isBestLineup = bestLineupRegex.find(html)?.groupValues?.get(1)?.toIntOrNull() == 1
    val numStarters = numStartersRegex.find(html)?.groupValues?.get(1)?.toIntOrNull()
    val minPos = minPosRegex.findAll(html).associate {
      it.groupValues[1].trim() to (it.groupValues[2].toIntOrNull() ?: 0)
    }
    val maxPos = maxPosRegex.findAll(html).associate {
      it.groupValues[1].trim() to (it.groupValues[2].toIntOrNull() ?: 0)
    }

    val catDesc = extractJsObjectBlock(html, "ls_cat_desc")?.let { block ->
      catEntryRegex.findAll(block).associate { it.groupValues[1] to it.groupValues[2] }
    }.orEmpty()

    val listCats = extractJsObjectBlock(html, "ls_list_cats")?.let { block ->
      listEntryRegex.findAll(block).map { it.groupValues[1] }.toSet()
    }.orEmpty()

    val teamPositions = extractJsObjectBlock(html, "ls_team_pos")?.let { block ->
      teamPosEntryRegex.findAll(block).map { it.groupValues[1] }.toSet()
    } ?: setOf("Def")

    val players = LinkedHashMap<String, MflAjaxPlayerMeta>()
    for (m in lsPlayerRegex.findAll(html)) {
      val id = m.groupValues[2].ifBlank { m.groupValues[1] }.trim()
      val pos = m.groupValues[4].trim()
      val nflTeam = m.groupValues[5].trim()
      val lpos = m.groupValues[6].trim()
      if (id.isNotEmpty()) {
        players[id] = MflAjaxPlayerMeta(
          id = id,
          pos = pos,
          nflTeam = nflTeam,
          rulePos = pos.ifBlank { lpos },
          lineupPos = lpos.ifBlank { pos }
        )
      }
    }

    val opponents = gameOppRegex.findAll(html).associate {
      it.groupValues[1].uppercase() to it.groupValues[2].uppercase()
    }
    val statuses = gameStatusRegex.findAll(html).associate {
      it.groupValues[1].uppercase() to it.groupValues[2].uppercase()
    }
    val kickoffSecs = gameTimeRegex.findAll(html).mapNotNull { m ->
      val t = m.groupValues[2].toLongOrNull() ?: return@mapNotNull null
      m.groupValues[1].uppercase() to t
    }.toMap()
    val hfaMap = hfaRegex.findAll(html).mapNotNull { m ->
      val v = m.groupValues[2].toDoubleOrNull() ?: return@mapNotNull null
      m.groupValues[1].trim() to v
    }.toMap()
    val adjustMap = adjustObjRegex.findAll(html).mapNotNull { m ->
      val v = m.groupValues[2].toDoubleOrNull() ?: return@mapNotNull null
      m.groupValues[1].trim() to v
    }.toMap()

    val ruleBlocks = parseScorePlayerRuleBlocks(html)

    return MflAjaxLeagueRules(
      xmlBaseUrl = xmlBase,
      usesIdps = usesIdps,
      catDesc = catDesc,
      listCats = listCats,
      teamPositions = teamPositions,
      players = players,
      nflGameOpponents = opponents,
      nflGameStatuses = statuses,
      ruleBlocks = ruleBlocks,
      nflGameKickoffSecs = kickoffSecs,
      precision = precision,
      isBestLineup = isBestLineup,
      numStarters = numStarters,
      minPosLimits = minPos,
      maxPosLimits = maxPos,
      homeFieldAdvantages = hfaMap,
      franchiseAdjustments = adjustMap
    )
  }

  fun parseLiveWeekStats(rawText: String): MflLiveWeekStats {
    if (rawText.isBlank()) return MflLiveWeekStats(emptyMap(), emptyMap())
    val playerStats = HashMap<String, MutableMap<String, String>>(1024)
    val teamStats = HashMap<String, MutableMap<String, String>>(64)
    var lastUpdateEpochSecs: Long? = null
    val normalized = rawText.replace("\r", "")
    for (rawLine in normalized.split('\n')) {
      val line = rawLine.trim()
      if (line.isEmpty()) continue
      val fields = line.split('|')
      val key = fields[0].trim()
      if (key.isEmpty() || key == "REFRESH" || key == "TICKER") continue
      if (key == "DATE") {
        lastUpdateEpochSecs = fields.getOrNull(1)?.trim()?.toLongOrNull()
        continue
      }
      val targetMap = if (key.all(Char::isDigit)) {
        playerStats.getOrPut(key) { LinkedHashMap() }
      } else {
        teamStats.getOrPut(key.uppercase()) { LinkedHashMap() }
      }
      for (i in 1 until fields.size) {
        val token = fields[i].trim()
        if (token.isEmpty()) continue
        val spaceIdx = token.indexOf(' ')
        if (spaceIdx <= 0) continue
        val code = token.substring(0, spaceIdx).trim()
        val value = token.substring(spaceIdx + 1).trim()
        if (code.isNotEmpty()) {
          targetMap[code] = value
        }
      }
    }
    return MflLiveWeekStats(
      playerStats = playerStats,
      teamStats = teamStats,
      lastUpdateEpochSecs = lastUpdateEpochSecs
    )
  }

  /**
   * Protects against MFL's non-atomic ~40s `live_stats_<week>.txt` rewrite window where an entire
   * active NFL game's team/player lines momentarily disappear for a single cycle.
   */
  fun mergePreservingActiveGames(
    previous: MflLiveWeekStats?,
    fresh: MflLiveWeekStats,
    rules: MflAjaxLeagueRules
  ): MflLiveWeekStats {
    if (previous == null || (previous.teamStats.isEmpty() && previous.playerStats.isEmpty())) {
      return fresh
    }
    val droppedTeams = previous.teamStats.keys.filter { it !in fresh.teamStats }.toSet()
    if (droppedTeams.isEmpty()) return fresh

    val mergedTeams = LinkedHashMap<String, Map<String, String>>(fresh.teamStats.size + droppedTeams.size)
    mergedTeams.putAll(fresh.teamStats)
    for (team in droppedTeams) {
      previous.teamStats[team]?.let { mergedTeams[team] = it }
    }

    val mergedPlayers = LinkedHashMap<String, Map<String, String>>(fresh.playerStats.size + 64)
    mergedPlayers.putAll(fresh.playerStats)
    for ((pid, prevMap) in previous.playerStats) {
      if (pid in mergedPlayers) continue
      val pTeam = rules.players[pid]?.nflTeam?.uppercase()
      if (pTeam == null || pTeam in droppedTeams) {
        mergedPlayers[pid] = prevMap
      }
    }

    return MflLiveWeekStats(
      playerStats = mergedPlayers,
      teamStats = mergedTeams,
      lastUpdateEpochSecs = fresh.lastUpdateEpochSecs ?: previous.lastUpdateEpochSecs
    )
  }

  internal fun resolveTeamGameClock(
    nflTeam: String,
    rules: MflAjaxLeagueRules,
    liveStats: MflLiveWeekStats
  ): Pair<String?, Int?> {
    val team = nflTeam.uppercase()
    val explicitStatus = rules.nflGameStatuses[team]?.uppercase()
    val teamMap = liveStats.teamStats[team]
    if (explicitStatus != null) {
      return when (explicitStatus) {
        "OVER", "FINAL" -> "OVER" to 0
        "BYE" -> "BYE" to 0
        "SCHED" -> "SCHED" to 3600
        "INPROG" -> "INPROG" to teamMap?.let(::parseSecsRemainingFromTeamStats)
        else -> explicitStatus to null
      }
    }
    val kickoffSec = rules.nflGameKickoffSecs[team]
    if (kickoffSec == 0L || rules.nflGameOpponents[team] == "BYE") {
      return "BYE" to 0
    }
    if (teamMap != null) {
      val quarter = teamMap["QUARTER"]?.trim()
      return when {
        quarter == null -> "INPROG" to null
        quarter.isEmpty() || quarter.equals("F", ignoreCase = true) -> "OVER" to 0
        else -> "INPROG" to parseSecsRemainingFromTeamStats(teamMap)
      }
    }
    val lastSec = liveStats.lastUpdateEpochSecs
    if (kickoffSec != null && lastSec != null && kickoffSec > lastSec) {
      return "SCHED" to 3600
    }
    return null to null
  }

  private fun parseSecsRemainingFromTeamStats(teamMap: Map<String, String>): Int? {
    val quarter = teamMap["QUARTER"]?.trim() ?: return null
    if (quarter.isEmpty() || quarter.equals("F", ignoreCase = true)) return 0
    val remRaw = teamMap["REMAINING"]?.trim().orEmpty()
    val remParts = remRaw.split(':')
    val periodSecs = if (remParts.size == 2) {
      (remParts[0].trim().toIntOrNull() ?: 0) * 60 + (remParts[1].trim().toIntOrNull() ?: 0)
    } else {
      0
    }
    return when {
      quarter.equals("H", ignoreCase = true) -> periodSecs + 1800
      quarter.equals("O", ignoreCase = true) -> periodSecs
      else -> {
        val qNum = quarter.toIntOrNull() ?: 4
        if (qNum > 4) periodSecs else periodSecs + (4 - qNum).coerceAtLeast(0) * 900
      }
    }
  }

  fun computeBreakdownsForPlayer(
    playerId: String,
    rawScore: RawMflPlayerScore?,
    fallbackPlayer: FantasyPlayer?,
    rules: MflAjaxLeagueRules,
    liveStats: MflLiveWeekStats
  ): List<ScoringBreakdownLine> {
    if (rules.ruleBlocks.isEmpty()) return emptyList()
    val ajaxMeta = rules.players[playerId]
    val rulePos = ajaxMeta?.rulePos?.ifBlank { null } ?: fallbackPlayer?.position?.ifBlank { null } ?: return emptyList()
    val nflTeam = (ajaxMeta?.nflTeam?.ifBlank { null } ?: fallbackPlayer?.team?.code)?.uppercase()
    if (nflTeam.isNullOrBlank() || nflTeam == "FA" || nflTeam == "FA*") return emptyList()

    val isTeamPos = rules.teamPositions.any { it.equals(rulePos, ignoreCase = true) } ||
      rulePos.equals("Def", ignoreCase = true) ||
      (fallbackPlayer?.isTeamUnit == true)

    val (gameStatus, _) = resolveTeamGameClock(nflTeam, rules, liveStats)
    val hasLiveOrFinalGame = gameStatus == "INPROG" || gameStatus == "OVER"
    val hasPlayerStats = !isTeamPos && liveStats.playerStats[playerId] != null
    val gameHasStarted = hasLiveOrFinalGame ||
      hasPlayerStats ||
      (rawScore != null && (rawScore.gameSecondsRemaining < 3600 || abs(rawScore.score) > 0.001))

    if (
      gameStatus == "SCHED" ||
      (rawScore != null && rawScore.gameSecondsRemaining >= 3600 && abs(rawScore.score) <= 0.001 && !hasLiveOrFinalGame && !hasPlayerStats)
    ) {
      return emptyList()
    }
    if (isTeamPos) {
      if (!gameHasStarted || liveStats.teamStats[nflTeam] == null) return emptyList()
    }

    val matchingBlocks = rules.ruleBlocks.filter { it.matches(rulePos) }
    if (matchingBlocks.isEmpty()) return emptyList()

    val oppTeam = rules.nflGameOpponents[nflTeam]
    val playerMap = liveStats.playerStats[playerId]
    val teamMap = liveStats.teamStats[nflTeam]
    val oppMap = oppTeam?.let { liveStats.teamStats[it] }

    val lines = ArrayList<ScoringBreakdownLine>()
    for (block in matchingBlocks) {
      var ruleIdx = 0
      while (ruleIdx < block.rules.size) {
        val anchor = block.rules[ruleIdx]
        var groupEnd = ruleIdx + 1
        while (
          groupEnd < block.rules.size &&
          block.rules[groupEnd].stat == anchor.stat &&
          block.rules[groupEnd].source == anchor.source
        ) {
          groupEnd++
        }
        val groupDefaultZero = (ruleIdx until groupEnd).any { block.rules[it].defaultZeroWhenMissing }
        val mapForSource = when (anchor.source) {
          MflStatSource.PLAYER -> if (isTeamPos) teamMap else playerMap
          MflStatSource.TEAM -> teamMap
          MflStatSource.OPP_TEAM -> oppMap
        }
        val rawValue = mapForSource?.get(anchor.stat) ?: if (groupDefaultZero) "0" else null
        if (rawValue != null) {
          val values = if (anchor.stat in rules.listCats || rawValue.contains(',')) {
            rawValue.split(',').map { it.trim() }.filter { it.isNotEmpty() }
          } else {
            listOf(rawValue)
          }
          for (singleVal in values) {
            for (idx in ruleIdx until groupEnd) {
              val rule = block.rules[idx]
              val pts = evaluateSingleValue(rule, singleVal) ?: continue
              val roundedPts = round(pts * 10_000.0) / 10_000.0
              if (abs(roundedPts) > 1e-6) {
                val categoryDesc = rules.catDesc[rule.stat]?.takeIf { it.isNotBlank() } ?: rule.stat
                val cleanCount = formatRawCount(singleVal)
                val hint = formatRuleHint(rule, categoryDesc)
                lines.add(
                  ScoringBreakdownLine(
                    category = categoryDesc,
                    count = cleanCount,
                    points = roundedPts,
                    ruleHint = hint
                  )
                )
              }
            }
          }
        }
        ruleIdx = groupEnd
      }
    }
    return lines
  }

  /**
   * Reconciles `export?TYPE=liveScoring` matchups with real-time `ajax_ls` + `live_stats_<week>.txt`
   * and `live_scoring_summary` breakdowns so player scores, breakdown sums, game clocks,
   * Best Ball optimal starters, and franchise scores never split-brain.
   */
  fun reconcileLiveMatchups(
    config: LeagueConfig,
    rawMatchups: List<RawMflMatchup>,
    playersDb: Map<String, FantasyPlayer>,
    summaryParsed: Map<String, ParsedPlayerSummaryBreakdown>,
    rules: MflAjaxLeagueRules?,
    liveStats: MflLiveWeekStats?,
    usedCachedLiveStats: Boolean = false
  ): LiveMatchupReconciliation {
    val precision = (rules?.precision ?: config.precision).coerceIn(0, 4)
    val scoreTolerance = if (precision == 0) 0.55 else 0.05
    val finalBreakdowns = LinkedHashMap<String, List<ScoringBreakdownLine>>()
    for ((pid, entry) in summaryParsed) {
      if (entry.lines.isNotEmpty()) {
        finalBreakdowns[pid] = entry.lines
      }
    }

    val reconciledScoreByPlayer = HashMap<String, Double>()
    val reconciledRemByPlayer = HashMap<String, Int>()
    var hasLaggingCachedStats = false

    val uniquePlayers = rawMatchups
      .flatMap { it.franchises }
      .flatMap { it.players }
      .distinctBy { it.playerId }

    for (p in uniquePlayers) {
      val fallbackPlayer = playersDb[p.playerId]
      val ajaxMeta = rules?.players?.get(p.playerId)
      val nflTeam = (ajaxMeta?.nflTeam?.ifBlank { null } ?: fallbackPlayer?.team?.code)?.uppercase()
      val teamClock = if (rules != null && liveStats != null && !nflTeam.isNullOrBlank()) {
        resolveTeamGameClock(nflTeam, rules, liveStats)
      } else {
        null to null
      }
      val resolvedRem = when (teamClock.first) {
        "INPROG" -> teamClock.second ?: p.gameSecondsRemaining
        "OVER", "BYE" -> 0
        "SCHED" -> 3600
        else -> p.gameSecondsRemaining
      }
      reconciledRemByPlayer[p.playerId] = resolvedRem

      val ajaxLines = if (rules != null && liveStats != null && rules.ruleBlocks.isNotEmpty()) {
        computeBreakdownsForPlayer(
          playerId = p.playerId,
          rawScore = p,
          fallbackPlayer = fallbackPlayer,
          rules = rules,
          liveStats = liveStats
        )
      } else {
        emptyList()
      }
      val ajaxSum = ajaxLines.sumOf { it.points }
      val ajaxOfficial = roundToPrecision(ajaxSum, precision)

      val summaryEntry = summaryParsed[p.playerId]
      val summaryLines = summaryEntry?.lines.orEmpty()
      val summaryRawSum = summaryLines.sumOf { it.points }
      val summaryOfficial = summaryEntry?.displayedScore ?: roundToPrecision(summaryRawSum, precision)

      val hasAnyScoreSignal = abs(p.score) > 0.001 || abs(ajaxOfficial) > 0.001 || summaryEntry != null
      if (usedCachedLiveStats && rules != null && liveStats != null && hasAnyScoreSignal) {
        if (ajaxLines.isEmpty() || abs(ajaxOfficial - p.score) > scoreTolerance) {
          val confirmedByFreshSummary =
            summaryEntry != null && ajaxLines.isNotEmpty() && abs(summaryOfficial - ajaxOfficial) <= scoreTolerance
          if (!confirmedByFreshSummary) {
            hasLaggingCachedStats = true
            val freshScore = if (summaryEntry != null && abs(summaryOfficial - p.score) > scoreTolerance) {
              summaryOfficial
            } else {
              p.score
            }
            if (summaryLines.isNotEmpty() && abs(summaryOfficial - freshScore) <= scoreTolerance) {
              finalBreakdowns[p.playerId] = summaryLines
            }
            reconciledScoreByPlayer[p.playerId] = freshScore
            continue
          }
        }
      }

      val teamOrPlayerInLiveStats = liveStats != null && (
        (!nflTeam.isNullOrBlank() && nflTeam in liveStats.teamStats) ||
          p.playerId in liveStats.playerStats
        )

      when {
        ajaxLines.isNotEmpty() && summaryLines.isNotEmpty() -> {
          val hasUnsupportedSummaryCat = rules != null && summaryLines.any { ln ->
            rules.catDesc.values.none { desc -> desc.equals(ln.category, ignoreCase = true) }
          }
          if (
            hasUnsupportedSummaryCat &&
            abs(summaryOfficial - p.score) <= scoreTolerance &&
            abs(ajaxOfficial - p.score) > scoreTolerance
          ) {
            finalBreakdowns[p.playerId] = summaryLines
            reconciledScoreByPlayer[p.playerId] = summaryOfficial
          } else if (summaryOfficial > ajaxOfficial + scoreTolerance && !teamOrPlayerInLiveStats) {
            finalBreakdowns[p.playerId] = summaryLines
            reconciledScoreByPlayer[p.playerId] = summaryOfficial
          } else {
            finalBreakdowns[p.playerId] = ajaxLines
            reconciledScoreByPlayer[p.playerId] = ajaxOfficial
          }
        }
        ajaxLines.isNotEmpty() -> {
          finalBreakdowns[p.playerId] = ajaxLines
          reconciledScoreByPlayer[p.playerId] = ajaxOfficial
        }
        summaryLines.isNotEmpty() -> {
          finalBreakdowns[p.playerId] = summaryLines
          reconciledScoreByPlayer[p.playerId] = if (rules == null && p.score > summaryOfficial + scoreTolerance) {
            p.score
          } else {
            summaryOfficial
          }
        }
        else -> {
          reconciledScoreByPlayer[p.playerId] = p.score
        }
      }
    }

    val effectiveBestBallConfig = if ((config.isBestBall || rules?.isBestLineup == true) && config.positionLimits.isEmpty() && rules != null && rules.maxPosLimits.isNotEmpty()) {
      val derivedLimits = LinkedHashMap<String, String>()
      for ((pos, maxLim) in rules.maxPosLimits) {
        val minLim = rules.minPosLimits[pos] ?: 0
        derivedLimits[pos] = if (minLim == maxLim) "$minLim" else "$minLim-$maxLim"
      }
      config.copy(
        isBestBall = true,
        starterCount = rules.numStarters ?: config.starterCount,
        positionLimits = derivedLimits
      )
    } else if (rules?.isBestLineup == true && !config.isBestBall) {
      config.copy(isBestBall = true)
    } else {
      config
    }

    val byeTeams = if (rules != null) {
      (
        rules.nflGameOpponents.filterValues { it.equals("BYE", ignoreCase = true) }.keys +
          rules.nflGameKickoffSecs.filterValues { it == 0L }.keys
        ).mapTo(LinkedHashSet()) { it.uppercase() }
    } else {
      emptySet()
    }

    val reconciledMatchups = rawMatchups.map { matchup ->
      RawMflMatchup(
        franchises = matchup.franchises.map { franchise ->
          if (franchise.players.isEmpty()) {
            franchise
          } else {
            val withReconciledScores = franchise.players.map { p ->
              p.copy(
                score = reconciledScoreByPlayer[p.playerId] ?: p.score,
                gameSecondsRemaining = reconciledRemByPlayer[p.playerId] ?: p.gameSecondsRemaining
              )
            }

            val finalPlayers = if (effectiveBestBallConfig.isBestBall) {
              val optimalStarterIds = BestBallAndPaceCalculator.solveBestBallOptimalStarterIds(
                players = withReconciledScores,
                config = effectiveBestBallConfig,
                playersDb = playersDb,
                ajaxPlayers = rules?.players.orEmpty(),
                byeTeams = byeTeams
              )
              withReconciledScores.map { p -> p.copy(isStarter = p.playerId in optimalStarterIds) }
            } else {
              withReconciledScores
            }

            val anyPlayerChanged = finalPlayers.indices.any { idx ->
              val orig = franchise.players[idx]
              val upd = finalPlayers[idx]
              orig.isStarter != upd.isStarter || abs(orig.score - upd.score) > 0.0005
            }

            val originalStarterSum = franchise.players.filter { it.isStarter }.sumOf { it.score }
            val teamAdjustment = if (rules != null) {
              (rules.homeFieldAdvantages[franchise.franchiseId] ?: 0.0) +
                (rules.franchiseAdjustments[franchise.franchiseId] ?: 0.0)
            } else if (abs(franchise.score) <= 0.001 && originalStarterSum > scoreTolerance) {
              0.0
            } else {
              franchise.score - originalStarterSum
            }

            val reconciledStarterSum = finalPlayers.filter { it.isStarter }.sumOf { it.score }
            val reconciledTeamScore = if (rules != null || anyPlayerChanged) {
              roundToPrecision(reconciledStarterSum + teamAdjustment, precision)
            } else {
              franchise.score
            }
            val startersOnly = finalPlayers.filter { it.isStarter }

            franchise.copy(
              score = reconciledTeamScore,
              playersCurrentlyPlaying = startersOnly.count { it.gameSecondsRemaining in 1..3599 },
              playersYetToPlay = startersOnly.count { it.gameSecondsRemaining >= 3600 },
              gameSecondsRemaining = startersOnly.sumOf { it.gameSecondsRemaining },
              players = finalPlayers
            )
          }
        }
      )
    }

    return LiveMatchupReconciliation(
      breakdowns = finalBreakdowns,
      matchups = reconciledMatchups,
      hasLaggingCachedStats = hasLaggingCachedStats,
      effectiveConfig = effectiveBestBallConfig,
      ajaxPlayers = rules?.players.orEmpty(),
      byeTeams = byeTeams
    )
  }

  internal fun roundToPrecision(value: Double, precision: Int): Double {
    val clamped = precision.coerceIn(0, 4)
    val factor = 10.0.pow(clamped)
    // Matches MFL's `format_points` (`points + 0.00000001` half-up stabilization)
    return round((value + 1e-8) * factor) / factor
  }

  private fun formatRuleHint(rule: MflCompiledScoringRule, categoryDesc: String): String {
    val lower = categoryDesc.lowercase()
    if (
      lower.startsWith("yd ") ||
      lower.contains("points allowed") ||
      lower.contains("yards allowed") ||
      lower.contains("point differential")
    ) {
      return ""
    }
    val form = rule.formula.trim()
    if (form.startsWith("*")) {
      val mult = form.substring(1).toDoubleOrNull() ?: return ""
      if (abs(mult) < 1e-6) return ""
      return when {
        lower.contains("yard") -> {
          val thousandths = abs(round(mult * 1000.0).toInt())
          if (thousandths % 10 == 0) "%+.2f/yd".format(mult) else "%+.3f/yd".format(mult)
        }
        lower.contains("reception") || lower.contains("catch") -> "%+.2f/rec".format(mult)
        lower == "rushes" || lower.contains("rushing attempt") || lower.contains("carries") -> "%+.2f/rush".format(mult)
        lower.contains("2-pt") || lower.contains("2pt") || lower.contains("two-point") || lower.contains("2 pointer") ->
          "%+.1f/2PT".format(mult)
        Regex("""\btd(?:s)?\b""").containsMatchIn(lower) || lower.contains("touchdown") -> "%+.1f/TD".format(mult)
        else -> "%+.2f ea".format(mult)
      }
    }
    if (form.contains('/')) {
      val slashIdx = form.indexOf('/')
      val ppuStr = form.substring(0, slashIdx).trim().ifEmpty { "1" }
      val unitStr = form.substring(slashIdx + 1).trim().ifEmpty { "1" }
      val hasUnitDot = '.' in unitStr
      if (!hasUnitDot && lower.contains("yard")) {
        return "$ppuStr/$unitStr yds"
      }
    }
    return ""
  }

  private fun evaluateSingleValue(rule: MflCompiledScoringRule, rawVal: String): Double? {
    val trimmed = rawVal.trim()
    if (trimmed.isEmpty()) return null
    val matchValue: Double
    val matched: Boolean
    if (trimmed.contains('&')) {
      val parts = trimmed.split('&')
      val c1 = parts.getOrNull(0)?.trim()?.toDoubleOrNull() ?: return null
      val c2 = parts.getOrNull(1)?.trim()?.toDoubleOrNull() ?: return null
      matched = c1 >= rule.lower && c1 <= rule.upper && c2 >= rule.lower && c2 <= rule.upper
      matchValue = c1
    } else {
      val num = trimmed.toDoubleOrNull() ?: return null
      matched = num >= rule.lower && num <= rule.upper
      matchValue = num
    }
    if (!matched) return null

    val form = rule.formula.trim()
    if (form.isEmpty()) return null
    return when {
      form.startsWith("*") -> {
        val mult = form.substring(1).toDoubleOrNull() ?: return null
        matchValue * mult
      }
      form.contains('/') -> {
        val slashIdx = form.indexOf('/')
        val ppuStr = form.substring(0, slashIdx).trim()
        val unitStr = form.substring(slashIdx + 1).trim().ifEmpty { "1" }
        val ppu = ppuStr.toDoubleOrNull()
        val rawUnit = unitStr.toDoubleOrNull() ?: 1.0
        val unit = if (rawUnit == 0.0) 1.0 else rawUnit
        val hasUnitDot = '.' in unitStr
        val hasPpuDot = '.' in ppuStr
        val hasBonus = rule.bonus.isNotBlank() && '/' !in rule.stat
        val baseInput = if (hasBonus) matchValue - rule.lower else matchValue

        var pts = if (!hasUnitDot) {
          (baseInput / unit).toInt().toDouble()
        } else {
          baseInput / unit
        }
        if (ppu != null && ppu != 0.0) {
          pts *= ppu
        }
        if (hasBonus) {
          val bonusVal = rule.bonus.trim().toDoubleOrNull() ?: 0.0
          pts += if (!hasUnitDot && !hasPpuDot) bonusVal.toInt().toDouble() else bonusVal
        }
        pts
      }
      else -> form.toDoubleOrNull()
    }
  }

  private fun formatRawCount(rawVal: String): String {
    val first = rawVal.substringBefore('&').trim()
    val asDouble = first.toDoubleOrNull() ?: return first
    val rounded = round(asDouble)
    return if (abs(asDouble - rounded) < 1e-6) {
      rounded.toLong().toString()
    } else {
      first
    }
  }

  private fun extractJsObjectBlock(html: String, varName: String): String? {
    val marker = Regex("""(?:var\s+)?$varName\s*=\s*\{""").find(html) ?: return null
    val openIdx = html.indexOf('{', startIndex = marker.range.first)
    if (openIdx == -1) return null
    val closeIdx = findMatchingBrace(html, openIdx) ?: return null
    return html.substring(openIdx + 1, closeIdx)
  }

  private fun parseScorePlayerRuleBlocks(html: String): List<MflPositionRuleBlock> {
    val fnMatch = Regex("""function\s+score_player\s*\([^)]*\)\s*\{""").find(html) ?: return emptyList()
    val fnOpenBrace = html.indexOf('{', startIndex = fnMatch.range.first)
    if (fnOpenBrace == -1) return emptyList()
    val fnCloseBrace = findMatchingBrace(html, fnOpenBrace) ?: html.length
    val body = html.substring(fnOpenBrace + 1, fnCloseBrace)

    val blocks = ArrayList<MflPositionRuleBlock>()
    var idx = 0
    var depth = 0
    while (idx < body.length) {
      val c = body[idx]
      when {
        c == '"' || c == '\'' -> idx = skipQuoted(body, idx)
        c == '{' -> {
          depth++
          idx++
        }
        c == '}' -> {
          depth = (depth - 1).coerceAtLeast(0)
          idx++
        }
        depth == 0 && body.startsWith("if", idx) && isKeywordBoundary(body, idx, 2) -> {
          val parenOpen = skipWhitespace(body, idx + 2)
          if (parenOpen < body.length && body[parenOpen] == '(') {
            val parenClose = findMatchingParen(body, parenOpen)
            if (parenClose != null) {
              val cond = body.substring(parenOpen + 1, parenClose)
              val blockOpen = skipWhitespace(body, parenClose + 1)
              if (blockOpen < body.length && body[blockOpen] == '{') {
                val blockClose = findMatchingBrace(body, blockOpen)
                if (blockClose != null) {
                  val blockContent = body.substring(blockOpen + 1, blockClose)
                  parsePositionCondition(cond)?.let { (posRegex, exactPositions) ->
                    val rules = parseBlockRules(blockContent)
                    if (rules.isNotEmpty()) {
                      blocks.add(
                        MflPositionRuleBlock(
                          posRegex = posRegex,
                          exactPositions = exactPositions,
                          rules = rules
                        )
                      )
                    }
                  }
                  idx = blockClose + 1
                  continue
                }
              }
            }
          }
          idx++
        }
        else -> idx++
      }
    }
    return blocks
  }

  private fun parsePositionCondition(cond: String): Pair<Regex?, Set<String>>? {
    val regexMatch = posRegexCond.find(cond)
    val compiledRegex = regexMatch?.let { m ->
      val pattern = m.groupValues[1]
      val opts = if ('i' in m.groupValues[2]) setOf(RegexOption.IGNORE_CASE) else emptySet()
      runCatching { Regex(pattern, opts) }.getOrNull()
    }
    val exactPositions = posEqualsCond.findAll(cond).map { it.groupValues[1].trim() }.filter { it.isNotEmpty() }.toSet()
    if (compiledRegex == null && exactPositions.isEmpty()) return null
    return compiledRegex to exactPositions
  }

  private fun parseBlockRules(blockContent: String): List<MflCompiledScoringRule> {
    val rules = ArrayList<MflCompiledScoringRule>()
    var currentStat: String? = null
    var currentSource = if (blockContent.contains("ls_tstats")) MflStatSource.TEAM else MflStatSource.PLAYER
    var currentDefaultZero = false

    val statements = blockContent.split('\n', ';')
    for (stmtRaw in statements) {
      val stmt = stmtRaw.trim()
      if (stmt.isEmpty()) continue

      val assign = valAssignRegex.find(stmt)
      if (assign != null) {
        val isTeam = assign.groupValues[1] == "t"
        val target = assign.groupValues[2]
        currentSource = when {
          isTeam && target == "opp" -> MflStatSource.OPP_TEAM
          isTeam -> MflStatSource.TEAM
          else -> MflStatSource.PLAYER
        }
        currentStat = assign.groupValues[3]
        currentDefaultZero = false
      }

      if (valZeroDefaultRegex.containsMatchIn(stmt)) {
        currentDefaultZero = true
      }

      val gp = lsGetPointsRegex.find(stmt)
      if (gp != null) {
        val stat = gp.groupValues[1]
        val lower = gp.groupValues[2].toDoubleOrNull() ?: 0.0
        val upper = gp.groupValues[3].toDoubleOrNull() ?: Double.MAX_VALUE
        val formula = gp.groupValues[4]
        val bonus = gp.groupValues[5]
        val useCurrent = stat == currentStat
        rules.add(
          MflCompiledScoringRule(
            stat = stat,
            source = if (useCurrent) currentSource else {
              if (blockContent.contains("ls_tstats")) MflStatSource.TEAM else MflStatSource.PLAYER
            },
            defaultZeroWhenMissing = if (useCurrent) currentDefaultZero else false,
            lower = lower,
            upper = upper,
            formula = formula,
            bonus = bonus
          )
        )
      }
    }
    return rules
  }

  private fun isKeywordBoundary(text: String, start: Int, len: Int): Boolean {
    val beforeOk = start == 0 || !text[start - 1].isLetterOrDigit() && text[start - 1] != '_'
    val afterIdx = start + len
    val afterOk = afterIdx >= text.length || !text[afterIdx].isLetterOrDigit() && text[afterIdx] != '_'
    return beforeOk && afterOk
  }

  private fun skipWhitespace(text: String, start: Int): Int {
    var i = start
    while (i < text.length && text[i].isWhitespace()) i++
    return i
  }

  private fun skipQuoted(text: String, start: Int): Int {
    val quote = text[start]
    var i = start + 1
    while (i < text.length) {
      val c = text[i]
      if (c == '\\') {
        i += 2
        continue
      }
      if (c == quote) return i + 1
      i++
    }
    return text.length
  }

  private fun findMatchingBrace(text: String, openIdx: Int): Int? = findMatchingDelimiter(text, openIdx, '{', '}')

  private fun findMatchingParen(text: String, openIdx: Int): Int? = findMatchingDelimiter(text, openIdx, '(', ')')

  private fun findMatchingDelimiter(text: String, openIdx: Int, openCh: Char, closeCh: Char): Int? {
    var depth = 0
    var i = openIdx
    while (i < text.length) {
      val c = text[i]
      when {
        c == '"' || c == '\'' -> i = skipQuoted(text, i)
        c == openCh -> {
          depth++
          i++
        }
        c == closeCh -> {
          depth--
          if (depth == 0) return i
          i++
        }
        else -> i++
      }
    }
    return null
  }
}
