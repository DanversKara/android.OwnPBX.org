package com.mhrgl.aipbx.ui

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.mhrgl.aipbx.R
import com.mhrgl.aipbx.data.ChatWebSocketManager

/**
 * Who is on this channel, and whether they would hear you.
 *
 * Three states, not two. Offline means no connection at all; available means connected and
 * listening; do-not-disturb means connected but the transmission will be saved rather than
 * played. Collapsing the last two would be the most misleading possible simplification: you
 * would key up believing someone is listening when they have deliberately said they are not.
 */
class PttRosterAdapter(
    private val myExtension: String,
) : RecyclerView.Adapter<PttRosterAdapter.ViewHolder>() {

    data class Member(
        val extension: String,
        val name: String,
        val online: Boolean,
        val availability: String,
    )

    private val items = mutableListOf<Member>()

    /** The person currently being heard, so the roster can show who is speaking. */
    private var speakingExt: String? = null

    fun submitList(newList: List<Member>) {
        items.clear()
        // Offline last: the people who can hear you are the ones worth reading first, and a
        // roster sorted by name alone buries them among the ones who cannot.
        items.addAll(
            newList.sortedWith(
                compareByDescending<Member> { it.online }
                    .thenBy { it.availability == ChatWebSocketManager.AVAILABILITY_DND }
                    .thenBy { it.name.ifEmpty { it.extension }.lowercase() }
            )
        )
        notifyDataSetChanged()
    }

    fun setSpeaking(extension: String?) {
        if (speakingExt == extension) return
        speakingExt = extension
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ViewHolder {
        val view = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_ptt_member, parent, false)
        return ViewHolder(view)
    }

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
        holder.bind(items[position], speakingExt, myExtension)
    }

    override fun getItemCount(): Int = items.size

    class ViewHolder(view: View) : RecyclerView.ViewHolder(view) {
        private val dot: View = view.findViewById(R.id.memberDot)
        private val name: TextView = view.findViewById(R.id.memberName)
        private val state: TextView = view.findViewById(R.id.memberState)

        fun bind(member: Member, speakingExt: String?, myExtension: String) {
            val context = itemView.context
            val label = member.name.ifEmpty { member.extension }
            name.text = if (member.extension == myExtension) {
                context.getString(R.string.ptt_member_you, label)
            } else {
                label
            }

            val dnd = member.availability == ChatWebSocketManager.AVAILABILITY_DND
            dot.setBackgroundResource(
                when {
                    !member.online -> R.drawable.ptt_dot_offline
                    dnd -> R.drawable.ptt_dot_dnd
                    else -> R.drawable.ptt_dot_online
                }
            )

            // Speaking beats the other states: it is the only one that is happening right
            // now, and it is what the eye is looking for while audio is playing.
            state.text = when {
                member.extension == speakingExt -> context.getString(R.string.ptt_member_speaking)
                !member.online -> context.getString(R.string.ptt_member_offline)
                dnd -> context.getString(R.string.ptt_member_dnd)
                else -> context.getString(R.string.ptt_member_listening)
            }
        }
    }
}
