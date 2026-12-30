package net.asksakis.massdroidv2.ui.shared

import androidx.compose.runtime.saveable.listSaver
import net.asksakis.massdroidv2.domain.connection.ServerAddressInput

/** Saves what is typed under Other server across a rotation. */
val ServerAddressInputSaver = listSaver<ServerAddressInput, String>(
    save = { listOf(it.address, it.port, it.portEdited.toString(), it.https.toString()) },
    restore = { ServerAddressInput(it[0], it[1], it[2].toBoolean(), it[3].toBoolean()) }
)
