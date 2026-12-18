package mx.kompara.sync.ask

import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CancellationException
import mx.kompara.sync.api.ApiClient
import mx.kompara.sync.api.ApiException
import mx.kompara.sync.config.PaywallConfigRepository
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Pregúntale a Kompara's one request (S-025): the question and the facts go to `POST /v1/ask`, and the reply is shown only
 * after [AskAnswerCheck] passes it, with each placeholder replaced by its fact's value. Nothing of the question, the facts
 * or the reply is logged or stored here.
 */
@Singleton
class AskService @Inject constructor(private val api: ApiClient, private val config: PaywallConfigRepository) : AskClient {
    override suspend fun ask(question: String, facts: List<AskFact>, missing: List<String>): AskOutcome {
        val reply = try {
            api.ask(AskRequestBody(question, facts, missing))
        } catch (e: CancellationException) {
            throw e
        } catch (e: ApiException) {
            return when {
                e.status == 429 && e.message == "daily_limit" -> AskOutcome.DailyLimit
                e.status == 400 -> AskOutcome.Rejected
                // TD-V4-91: the route is not mounted, Ask is off on the server: hide the entry now (best effort).
                e.status == 404 -> AskOutcome.SwitchedOff.also {
                    try { config.askSwitchedOff() } catch (c: CancellationException) { throw c } catch (_: Exception) { }
                }
                else -> AskOutcome.Unavailable
            }
        } catch (_: IOException) {
            // No network, a dropped connection or a timeout (Ktor's timeouts are IOExceptions too).
            return AskOutcome.NoConnection
        } catch (_: Exception) {
            // A 200 whose body is not JSON.
            return AskOutcome.Rejected
        }
        return when (val checked = AskAnswerCheck.check(reply, facts.map { it.id }.toSet())) {
            is AskAnswerCheck.Result.Failed -> AskOutcome.Rejected
            is AskAnswerCheck.Result.Passed -> AskOutcome.Answered(checked.kind, AskAnswerCheck.substitute(checked.answer, facts))
        }
    }
}

@Module
@InstallIn(SingletonComponent::class)
abstract class AskModule {
    @Binds abstract fun bindAskClient(service: AskService): AskClient
}
