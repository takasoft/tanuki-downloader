package io.takasoft.tanukidownloader;

import android.app.Instrumentation;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;

/**
 * Gives the app lasting access to a folder, or takes it away, like Android's folder picker and its settings do. Only the
 * storage provider itself may do that, so this runs in its process, which Android allows for root on an emulator. The
 * small emulator image has no folder picker. In Java, because the app's Kotlin library isn't there.
 */
public final class FolderGrant extends Instrumentation {
    private Bundle arguments;

    @Override
    public void onCreate(Bundle arguments) {
        super.onCreate(arguments);
        this.arguments = arguments;
        start();
    }

    @Override
    public void onStart() {
        Uri folder = Uri.parse(arguments.getString("folder"));
        int access = Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION;
        if (arguments.getString("revoke") == null) {
            getTargetContext().grantUriPermission(arguments.getString("to"), folder,
                    access | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION);
        } else {
            getTargetContext().revokeUriPermission(arguments.getString("to"), folder, access);
        }
        Bundle result = new Bundle();
        result.putString("folder", "done");
        finish(0, result);
    }
}
