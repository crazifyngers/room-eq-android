package app.roomeq.android.ma

/** Base class for every error the MA client raises. */
open class MaException(message: String, val errorCode: Int? = null, cause: Throwable? = null) :
    Exception(message, cause)

/** The URL is not wss:// (or https://, which is rewritten to wss://). The TLS rule: no plain ws/http. */
class MaInsecureUrlException(message: String) : MaException(message)

/** Socket could not be opened, closed early, or a request timed out. */
class MaConnectionException(message: String, cause: Throwable? = null) : MaException(message, null, cause)

/** Error code 20 (AuthenticationRequired) or 21/23 (InvalidToken): the token is missing, wrong or expired. */
class MaAuthException(message: String, errorCode: Int?) : MaException(message, errorCode)

/**
 * Error code 22 (InsufficientPermissions): the token's user lacks the scope. config/players/dsp/save,
 * dsp_presets/save and apply_preset need config.players.write, i.e. an ADMIN long-lived token.
 */
class MaMissingScopeException(message: String, errorCode: Int?) : MaException(message, errorCode)

/** Any other error result from the server. */
class MaCommandException(val command: String, errorCode: Int, details: String?) :
    MaException("MA command '$command' failed (code $errorCode): ${details ?: "no details"}", errorCode)

/**
 * The player is grouped, so MA forces its DSP off (or uses another player's) and a DSP write or a
 * measurement through it would not mean what we think. Measure ungrouped.
 */
class MaGroupedPlayerException(val playerId: String, message: String) : MaException(message)
