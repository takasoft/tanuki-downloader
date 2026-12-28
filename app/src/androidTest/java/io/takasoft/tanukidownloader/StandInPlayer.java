package io.takasoft.tanukidownloader;

import android.app.Activity;
import android.content.Intent;
import android.database.Cursor;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Bundle;
import android.os.ParcelFileDescriptor;
import android.os.Process;
import android.provider.OpenableColumns;
import android.widget.TextView;
import java.io.FileInputStream;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.security.MessageDigest;

/**
 * A stand-in for another player app. It reads the file it was given the way a player does and shows
 * what it found, one fact per line, for the test to read from the screen.
 *
 * This is Java on purpose. The test APK leaves out libraries the app already has, including Kotlin's,
 * and this activity runs in its own process where only the test APK is loaded.
 */
public class StandInPlayer extends Activity {
    /** The same player under a second name, so that Android has two to choose from. */
    public static class Second extends StandInPlayer {}

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        TextView text = new TextView(this);
        text.setPadding(40, 300, 40, 40);
        text.setText(describe());
        setContentView(text);
    }

    private String describe() {
        Intent intent = getIntent();
        StringBuilder out = new StringBuilder("stand-in=").append(getComponentName().getClassName())
                .append("\nuid=").append(Process.myUid())
                .append("\naction=").append(intent.getAction())
                .append("\ntype=").append(intent.getType());
        try {
            Uri uri = Intent.ACTION_SEND.equals(intent.getAction())
                    ? (Uri) intent.getParcelableExtra(Intent.EXTRA_STREAM) : intent.getData();
            out.append("\nresolved=").append(getContentResolver().getType(uri));
            try (Cursor row = getContentResolver().query(uri, null, null, null, null)) {
                row.moveToFirst();
                out.append("\nname=").append(row.getString(row.getColumnIndexOrThrow(OpenableColumns.DISPLAY_NAME)))
                        .append("\nsize=").append(row.getLong(row.getColumnIndexOrThrow(OpenableColumns.SIZE)));
            }
            try (ParcelFileDescriptor file = getContentResolver().openFileDescriptor(uri, "r");
                 FileInputStream input = new FileInputStream(file.getFileDescriptor())) {
                FileChannel channel = input.getChannel();
                // Backwards, as when a listener drags the position to the end and then to the start.
                out.append("\nsecond half=").append(hash(channel, channel.size() / 2, channel.size()))
                        .append("\nfirst half=").append(hash(channel, 0, channel.size() / 2));
            }
            MediaMetadataRetriever media = new MediaMetadataRetriever();
            media.setDataSource(this, uri);
            out.append("\nduration=").append(media.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION));
            media.release();
            try {
                getContentResolver().openFileDescriptor(uri, "w").close();
                out.append("\nwritable=yes");
            } catch (Exception expected) {
                out.append("\nwritable=no");
            }
        } catch (Exception e) {
            out.append("\nfailed=").append(e);
        }
        return out.append("\nend").toString();
    }

    private static String hash(FileChannel channel, long from, long to) throws Exception {
        MessageDigest digest = MessageDigest.getInstance("SHA-256");
        ByteBuffer buffer = ByteBuffer.allocate(64 * 1024);
        channel.position(from);
        for (long left = to - from; left > 0; ) {
            buffer.clear();
            buffer.limit((int) Math.min(buffer.capacity(), left));
            int count = channel.read(buffer);
            if (count < 0) throw new java.io.EOFException("The file ended early");
            digest.update(buffer.array(), 0, count);
            left -= count;
        }
        StringBuilder hex = new StringBuilder();
        for (byte b : digest.digest()) hex.append(String.format("%02x", b));
        return hex.toString();
    }
}
