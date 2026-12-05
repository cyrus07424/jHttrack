package constants;

import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * 環境設定.
 *
 * @author cyrus
 */
public interface Configurations {

	/**
	 * 出力先ルートディレクトリ.
	 */
	Path OUTPUT_ROOT = Paths.get("downloads");

	/**
	 * ユーザーエージェント.
	 */
	String USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64; rv:153.0) Gecko/20100101 Firefox/153.0";

	/**
	 * タイムアウト時間（ミリ秒）.
	 */
	int TIMEOUT_MILLIS = 10000;

	/**
	 * Accept-Language ヘッダ.
	 */
	String ACCEPT_LANGUAGE = "ja,en-US;q=0.9,en;q=0.8";

	/**
	 * Accept ヘッダ.
	 */
	String ACCEPT = "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8";

	/**
	 * Keep-Alive ヘッダ値.
	 */
	String KEEP_ALIVE = "300";

	/**
	 * リクエスト間の待機時間（ミリ秒）.
	 */
	int REQUEST_DELAY_MILLIS = 700;

	/**
	 * クロールの最大深度.
	 */
	int MAX_DEPTH = Integer.MAX_VALUE;

	/**
	 * BASIC認証の最大リトライ回数。
	 */
	int MAX_BASIC_AUTH_RETRIES = 3;

	/**
	 * 同一ホストのみクロールするかどうか.
	 */
	boolean SAME_HOST_ONLY = true;

	/**
	 * 既存ファイルを上書きするかどうか.
	 */
	boolean OVERWRITE = true;

	/**
	 * Referer ヘッダ.
	 */
	String REFERER = "https://booth.pm/";

	/**
	 * Sec-Fetch-Dest ヘッダ.
	 */
	String SEC_FETCH_DEST = "document";

	/**
	 * Sec-Fetch-Mode ヘッダ.
	 */
	String SEC_FETCH_MODE = "navigate";

	/**
	 * Sec-Fetch-User ヘッダ.
	 */
	String SEC_FETCH_USER = "?1";

	/**
	 * Accept-Encoding ヘッダ.
	 */
	String ACCEPT_ENCODING = "gzip, deflate, br, zstd";

	/**
	 * Sec-GPC ヘッダ.
	 */
	String SEC_GPC = "1";

	/**
	 * Alt-Used ヘッダを付与するかどうか.
	 */
	boolean SEND_ALT_USED = true;

	/**
	 * Priority ヘッダ.
	 */
	String PRIORITY = "u=0, i";

	/**
	 * Sec-Fetch-Site ヘッダ.
	 */
	String SEC_FETCH_SITE = "same-origin";

	/**
	 * 手動でCookieを追加したい場合に指定（未指定なら空文字）。
	 */
	String EXTRA_COOKIE = "";
}