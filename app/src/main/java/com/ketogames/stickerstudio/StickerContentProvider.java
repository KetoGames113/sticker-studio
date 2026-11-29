package com.ketogames.stickerstudio;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.content.Context;
import android.content.UriMatcher;
import android.content.res.AssetFileDescriptor;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import android.text.TextUtils;

import java.io.File;
import java.io.FileNotFoundException;
import java.util.Collections;
import java.util.List;

/** Implements the ContentProvider contract that WhatsApp reads sticker packs from. */
public class StickerContentProvider extends ContentProvider {
    public static final String STICKER_PACK_IDENTIFIER_IN_QUERY = "sticker_pack_identifier";
    public static final String STICKER_PACK_NAME_IN_QUERY = "sticker_pack_name";
    public static final String STICKER_PACK_PUBLISHER_IN_QUERY = "sticker_pack_publisher";
    public static final String STICKER_PACK_ICON_IN_QUERY = "sticker_pack_icon";
    public static final String ANDROID_APP_DOWNLOAD_LINK_IN_QUERY = "android_play_store_link";
    public static final String IOS_APP_DOWNLOAD_LINK_IN_QUERY = "ios_app_download_link";
    public static final String PUBLISHER_EMAIL = "sticker_pack_publisher_email";
    public static final String PUBLISHER_WEBSITE = "sticker_pack_publisher_website";
    public static final String PRIVACY_POLICY_WEBSITE = "sticker_pack_privacy_policy_website";
    public static final String LICENSE_AGREEMENT_WEBSITE = "sticker_pack_license_agreement_website";
    public static final String IMAGE_DATA_VERSION = "image_data_version";
    public static final String AVOID_CACHE = "whatsapp_will_not_cache_stickers";
    public static final String ANIMATED_STICKER_PACK = "animated_sticker_pack";

    public static final String STICKER_FILE_NAME_IN_QUERY = "sticker_file_name";
    public static final String STICKER_FILE_EMOJI_IN_QUERY = "sticker_emoji";
    public static final String STICKER_FILE_ACCESSIBILITY_TEXT_IN_QUERY = "sticker_accessibility_text";

    private static final String METADATA = "metadata";
    private static final String STICKERS = "stickers";
    private static final String STICKERS_ASSET = "stickers_asset";

    private static final int METADATA_CODE = 1;
    private static final int METADATA_CODE_FOR_SINGLE_PACK = 2;
    private static final int STICKERS_CODE = 3;
    private static final int STICKERS_ASSET_CODE = 4;

    private final UriMatcher matcher = new UriMatcher(UriMatcher.NO_MATCH);

    @Override
    public boolean onCreate() {
        String a = BuildConfig.AUTHORITY;
        matcher.addURI(a, METADATA, METADATA_CODE);
        matcher.addURI(a, METADATA + "/*", METADATA_CODE_FOR_SINGLE_PACK);
        matcher.addURI(a, STICKERS + "/*", STICKERS_CODE);
        matcher.addURI(a, STICKERS_ASSET + "/*/*", STICKERS_ASSET_CODE);
        return true;
    }

    @Override
    public Cursor query(Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) {
        Context c = getContext();
        if (c == null) return null;
        switch (matcher.match(uri)) {
            case METADATA_CODE:
                return packCursor(uri, PackStore.list(c));
            case METADATA_CODE_FOR_SINGLE_PACK: {
                PackStore.Pack p = PackStore.get(c, uri.getLastPathSegment());
                return packCursor(uri, p == null ? Collections.emptyList() : Collections.singletonList(p));
            }
            case STICKERS_CODE: {
                MatrixCursor cur = new MatrixCursor(new String[]{STICKER_FILE_NAME_IN_QUERY, STICKER_FILE_EMOJI_IN_QUERY, STICKER_FILE_ACCESSIBILITY_TEXT_IN_QUERY});
                PackStore.Pack p = PackStore.get(c, uri.getLastPathSegment());
                if (p != null) for (PackStore.Sticker s : p.stickers)
                    cur.addRow(new Object[]{s.file, TextUtils.join(",", s.emojis), s.accessibility});
                cur.setNotificationUri(c.getContentResolver(), uri);
                return cur;
            }
            default:
                throw new IllegalArgumentException("Unknown URI: " + uri);
        }
    }

    private Cursor packCursor(Uri uri, List<PackStore.Pack> packs) {
        MatrixCursor cur = new MatrixCursor(new String[]{
                STICKER_PACK_IDENTIFIER_IN_QUERY, STICKER_PACK_NAME_IN_QUERY, STICKER_PACK_PUBLISHER_IN_QUERY,
                STICKER_PACK_ICON_IN_QUERY, ANDROID_APP_DOWNLOAD_LINK_IN_QUERY, IOS_APP_DOWNLOAD_LINK_IN_QUERY,
                PUBLISHER_EMAIL, PUBLISHER_WEBSITE, PRIVACY_POLICY_WEBSITE, LICENSE_AGREEMENT_WEBSITE,
                IMAGE_DATA_VERSION, AVOID_CACHE, ANIMATED_STICKER_PACK});
        for (PackStore.Pack p : packs) {
            cur.addRow(new Object[]{p.id, p.name, p.publisher, p.tray, "", "", "", "", "", "",
                    String.valueOf(p.version), 0, p.animated ? 1 : 0});
        }
        if (getContext() != null) cur.setNotificationUri(getContext().getContentResolver(), uri);
        return cur;
    }

    @Override
    public AssetFileDescriptor openAssetFile(Uri uri, String mode) throws FileNotFoundException {
        if (matcher.match(uri) != STICKERS_ASSET_CODE) throw new FileNotFoundException(uri.toString());
        List<String> seg = uri.getPathSegments();
        if (seg.size() != 3) throw new FileNotFoundException(uri.toString());
        String id = seg.get(1), file = seg.get(2);
        if (!PackStore.safeId(id) || file.contains("/") || file.contains("..")) throw new FileNotFoundException(uri.toString());
        File f = new File(PackStore.dir(getContext(), id), file);
        if (!f.isFile()) throw new FileNotFoundException(uri.toString());
        ParcelFileDescriptor pfd = ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY);
        return new AssetFileDescriptor(pfd, 0, f.length());
    }

    @Override
    public String getType(Uri uri) {
        switch (matcher.match(uri)) {
            case METADATA_CODE: return "vnd.android.cursor.dir/vnd." + BuildConfig.AUTHORITY + "." + METADATA;
            case METADATA_CODE_FOR_SINGLE_PACK: return "vnd.android.cursor.item/vnd." + BuildConfig.AUTHORITY + "." + METADATA;
            case STICKERS_CODE: return "vnd.android.cursor.dir/vnd." + BuildConfig.AUTHORITY + "." + STICKERS;
            case STICKERS_ASSET_CODE: {
                String n = uri.getLastPathSegment();
                return n != null && n.endsWith(".png") ? "image/png" : "image/webp";
            }
            default: throw new IllegalArgumentException("Unknown URI: " + uri);
        }
    }

    @Override public Uri insert(Uri uri, ContentValues values) { throw new UnsupportedOperationException(); }
    @Override public int delete(Uri uri, String s, String[] a) { throw new UnsupportedOperationException(); }
    @Override public int update(Uri uri, ContentValues v, String s, String[] a) { throw new UnsupportedOperationException(); }
}
