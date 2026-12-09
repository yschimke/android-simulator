package ee.schimke.composeai.samples.pollserver

import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.Color
import ee.schimke.composeai.rccreation.bridge.ExperimentalRcCreationApi
import ee.schimke.composeai.rccreation.bridge.LocalRcHostBridge
import ee.schimke.composeai.rccreation.compose.layout.RemoteAlignment
import ee.schimke.composeai.rccreation.compose.layout.RemoteArrangement
import ee.schimke.composeai.rccreation.compose.layout.RemoteBox
import ee.schimke.composeai.rccreation.compose.layout.RemoteColumn
import ee.schimke.composeai.rccreation.compose.layout.RemoteComposable
import ee.schimke.composeai.rccreation.compose.layout.RemoteRow
import ee.schimke.composeai.rccreation.compose.layout.RemoteText
import ee.schimke.composeai.rccreation.compose.modifier.RemoteModifier
import ee.schimke.composeai.rccreation.compose.modifier.RemoteRole
import ee.schimke.composeai.rccreation.compose.modifier.background
import ee.schimke.composeai.rccreation.compose.modifier.border
import ee.schimke.composeai.rccreation.compose.modifier.clickable
import ee.schimke.composeai.rccreation.compose.modifier.clip
import ee.schimke.composeai.rccreation.compose.modifier.fillMaxWidth
import ee.schimke.composeai.rccreation.compose.modifier.height
import ee.schimke.composeai.rccreation.compose.modifier.padding
import ee.schimke.composeai.rccreation.compose.shapes.RemoteRoundedCornerShape
import ee.schimke.composeai.rccreation.compose.state.RemoteColor
import ee.schimke.composeai.rccreation.compose.state.rdp
import ee.schimke.composeai.rccreation.compose.state.rs
import ee.schimke.composeai.rccreation.compose.state.rsp
import ee.schimke.composeai.rccreation.compose.text.RemoteFontWeight

/**
 * One poll's state, read by its composition: every write recomposes the card. Written from the
 * server's routes inside `Snapshot.withMutableSnapshot`, and from the card's own vote actions.
 */
class Poll(val id: String, val question: String, options: List<Pair<String, Int>>) {
  val labels: List<String> = options.map { it.first }
  val votes = mutableStateListOf<Int>().apply { addAll(options.map { it.second }) }
  /** The option this sample's one viewer voted for, or null. */
  val voted = mutableStateOf<Int?>(null)
  val closed = mutableStateOf(false)

  val total: Int
    get() = votes.sum()

  fun share(option: Int): Int = if (total == 0) 0 else (votes[option] * 100 + total / 2) / total

  /** A vote from the viewer, once. */
  fun vote(option: Int) {
    if (closed.value || voted.value != null || option !in labels.indices) return
    votes[option] = votes[option] + 1
    voted.value = option
  }
}

private val Ink = Color(0xFF1B1B1F)
private val Muted = Color(0xFF5E5E66)
private val Track = Color(0xFFE6E1EC)
private val Bar = Color(0xFF6750A4)
private val Mine = Color(0xFF386A20)
private val Card = Color(0xFFF7F2FA)
private val Winner = Color(0xFFFFF1C7)
private val WinnerEdge = Color(0xFFB98900)

/**
 * The poll card: while it is open, a question and a tappable row per option, its bar and share
 * growing as votes come in; once it is closed, a different layout, the final results with the
 * winner first. The switch is a recomposition to other components, not a value bound into one
 * layout.
 */
@OptIn(ExperimentalRcCreationApi::class)
@Composable
@RemoteComposable
fun PollCard(poll: Poll) {
  RemoteColumn(
    modifier =
      RemoteModifier.fillMaxWidth()
        .clip(RemoteRoundedCornerShape(16.rdp))
        .background(RemoteColor(Card))
        .padding(16.rdp),
    verticalArrangement = RemoteArrangement.spacedBy(10.rdp),
  ) {
    if (poll.closed.value) ClosedPoll(poll) else OpenPoll(poll)
  }
}

@OptIn(ExperimentalRcCreationApi::class)
@Composable
@RemoteComposable
private fun OpenPoll(poll: Poll) {
  RemoteText(
    poll.question.rs,
    // The card's width, so a long question wraps rather than runs off.
    modifier = RemoteModifier.fillMaxWidth(),
    color = RemoteColor(Ink),
    fontSize = 18.rsp,
    fontWeight = RemoteFontWeight.SemiBold,
  )
  poll.labels.forEachIndexed { option, label ->
    key(option) {
      // A host action per option: the player sends it up the stream, and the composition handles
      // it.
      val vote = LocalRcHostBridge.current.action("vote:$option") { poll.vote(option) }
      val mine = poll.voted.value == option
      RemoteColumn(
        modifier =
          RemoteModifier.fillMaxWidth()
            .clip(RemoteRoundedCornerShape(10.rdp))
            .clickable(vote, role = RemoteRole.Button)
            .padding(4.rdp),
        verticalArrangement = RemoteArrangement.spacedBy(4.rdp),
      ) {
        RemoteRow(
          modifier = RemoteModifier.fillMaxWidth(),
          horizontalArrangement = RemoteArrangement.SpaceBetween,
        ) {
          RemoteText(
            (if (mine) "✓ $label" else label).rs,
            color = RemoteColor(if (mine) Mine else Ink),
            fontSize = 15.rsp,
            fontWeight = if (mine) RemoteFontWeight.Bold else null,
          )
          RemoteText("${poll.share(option)}%".rs, color = RemoteColor(Muted), fontSize = 15.rsp)
        }
        ShareBar(poll.share(option), if (mine) Mine else Bar)
      }
    }
  }
  RemoteText(
    (if (poll.voted.value == null) "${poll.total} votes · tap to vote"
      else "${poll.total} votes · thanks for voting")
      .rs,
    color = RemoteColor(Muted),
    fontSize = 13.rsp,
  )
}

@Composable
@RemoteComposable
private fun ShareBar(percent: Int, color: Color) {
  RemoteBox(
    modifier =
      RemoteModifier.fillMaxWidth()
        .height(8.rdp)
        .clip(RemoteRoundedCornerShape(4.rdp))
        .background(RemoteColor(Track)),
  ) {
    if (percent > 0) {
      RemoteBox(
        modifier =
          RemoteModifier.fillMaxWidth(percent / 100f)
            .height(8.rdp)
            .clip(RemoteRoundedCornerShape(4.rdp))
            .background(RemoteColor(color)),
      )
    }
  }
}

@Composable
@RemoteComposable
private fun ClosedPoll(poll: Poll) {
  RemoteText("POLL CLOSED · FINAL RESULTS".rs, color = RemoteColor(Muted), fontSize = 12.rsp)
  RemoteText(
    poll.question.rs,
    // The card's width, so a long question wraps rather than runs off.
    modifier = RemoteModifier.fillMaxWidth(),
    color = RemoteColor(Ink),
    fontSize = 18.rsp,
    fontWeight = RemoteFontWeight.SemiBold,
  )
  val ranked = poll.labels.indices.sortedByDescending { poll.votes[it] }
  val winner = ranked.first()
  // The winner gets a banner of its own.
  key("winner") {
    RemoteColumn(
      modifier =
        RemoteModifier.fillMaxWidth()
          .clip(RemoteRoundedCornerShape(12.rdp))
          .background(RemoteColor(Winner))
          .border(1.rdp, RemoteColor(WinnerEdge), RemoteRoundedCornerShape(12.rdp))
          .padding(12.rdp),
      horizontalAlignment = RemoteAlignment.CenterHorizontally,
      verticalArrangement = RemoteArrangement.spacedBy(2.rdp),
    ) {
      RemoteText("WINNER".rs, color = RemoteColor(WinnerEdge), fontSize = 12.rsp)
      RemoteText(
        poll.labels[winner].rs,
        color = RemoteColor(Ink),
        fontSize = 22.rsp,
        fontWeight = RemoteFontWeight.Bold,
      )
      RemoteText(
        "${poll.share(winner)}% · ${poll.votes[winner]} of ${poll.total} votes".rs,
        color = RemoteColor(Muted),
        fontSize = 13.rsp,
      )
    }
  }
  // The rest, ranked, as plain lines.
  ranked.drop(1).forEachIndexed { place, option ->
    key("rank-$option") {
      RemoteRow(
        modifier = RemoteModifier.fillMaxWidth().padding(horizontal = 4.rdp),
        horizontalArrangement = RemoteArrangement.SpaceBetween,
      ) {
        RemoteText(
          "${place + 2}. ${poll.labels[option]}".rs,
          color = RemoteColor(Ink),
          fontSize = 15.rsp,
        )
        RemoteText(
          "${poll.share(option)}% (${poll.votes[option]})".rs,
          color = RemoteColor(Muted),
          fontSize = 15.rsp,
        )
      }
    }
  }
  poll.voted.value?.let { mine ->
    RemoteText(
      (if (mine == winner) "You picked the winner." else "You voted for ${poll.labels[mine]}.").rs,
      color = RemoteColor(Mine),
      fontSize = 13.rsp,
    )
  }
}
