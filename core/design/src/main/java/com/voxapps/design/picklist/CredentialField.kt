package com.voxapps.design.picklist

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.voxapps.design.CommittedTextField

/**
 * A secret, typed and stored the way every secret in settings is: masked until focused, written
 * when the field is finished with, and replaced by an external change only while nobody is editing.
 *
 * A thin wrapper over [CommittedTextField] because the behaviour is not specific to secrets — an
 * endpoint typed by hand needs the same, and uses that field directly.
 *
 * The "where do I get one of these" line above the field is about the place that the service's own
 * declaration names, and links to it where the sentence holds its host. [CredentialHelpLink] draws
 * the line, the same one the connection test uses, so a service explains itself the same way beside
 * either.
 */
@Composable
fun CredentialField(
    stored: String,
    label: String,
    onCommit: (String) -> Unit,
    identity: Any,
    modifier: Modifier = Modifier,
    helpUrl: String? = null,
    helpText: String? = null
) {
    Spacer(modifier = Modifier.height(8.dp))

    CredentialHelpLink(helpUrl, helpText)

    CommittedTextField(
        stored = stored,
        // Just "API key": the field sits directly under whatever it belongs to, so naming that again
        // is noise — and reads badly for an engine whose own label ends in API ("OpenAI Whisper API
        // API key").
        label = label,
        onCommit = onCommit,
        identity = identity,
        modifier = modifier,
        masked = true
    )
}
