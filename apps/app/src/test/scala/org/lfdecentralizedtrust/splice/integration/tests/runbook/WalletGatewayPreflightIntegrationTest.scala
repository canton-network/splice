package org.lfdecentralizedtrust.splice.integration.tests.runbook

import org.lfdecentralizedtrust.splice.integration.EnvironmentDefinition
import org.lfdecentralizedtrust.splice.integration.tests.FrontendIntegrationTest
import org.lfdecentralizedtrust.splice.integration.tests.runbook.WalletGatewayPreflightIntegrationTestBase.*
import org.lfdecentralizedtrust.splice.util.*
import org.lfdecentralizedtrust.splice.util.Auth0Util.WithAuth0Support

import java.net.URI
import java.net.http.{HttpClient, HttpRequest, HttpResponse}
import java.time.Duration
import scala.util.{Failure, Random, Success, Try}

abstract class WalletGatewayPreflightIntegrationTestBase
    extends FrontendIntegrationTest("wallet-gateway-user")
    with PreflightIntegrationTestUtil
    with WalletGatewayFrontendTestUtil
    with FrontendLoginUtil
    with WithAuth0Support {

  override lazy val resetRequiredTopologyState: Boolean = false
  override protected def runTokenStandardCliSanityCheck: Boolean = false

  protected val auth0: Auth0Util
  protected val isDevNet: Boolean = true

  // Set once the test knows whether the validator is deployed with auth
  private var gatewayUser: Option[GatewayUser] = None

  protected def validatorName: String

  protected lazy val walletUiUrl =
    s"https://wallet.${validatorName}.${sys.env("NETWORK_APPS_ADDRESS")}/"
  override protected lazy val walletGatewayUrl =
    s"https://walletgateway.${validatorName}.${sys.env("NETWORK_APPS_ADDRESS")}/"
  override protected lazy val portfolioUrl =
    s"https://portfolio.${validatorName}.${sys.env("NETWORK_APPS_ADDRESS")}/"
  override protected lazy val walletGatewayNetworkName = s"Splice ${validatorName}"

  protected def isWalletGatewayDeployed: Boolean = {
    val client = HttpClient
      .newBuilder()
      .followRedirects(HttpClient.Redirect.NORMAL)
      .connectTimeout(Duration.ofSeconds(10))
      .build()
    val request = HttpRequest
      .newBuilder(URI.create(s"${walletGatewayUrl}readyz"))
      .timeout(Duration.ofSeconds(10))
      .GET()
      .build()
    Try(client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode()) match {
      case Success(200) => true
      case Success(status) =>
        logger.info(s"Wallet gateway readiness probe at ${request.uri} returned $status")
        false
      case Failure(e) =>
        logger.info(s"Wallet gateway readiness probe at ${request.uri} failed: $e")
        false
    }
  }

  // A validator deployed without auth (`disableAuth`) asks for a user name on its wallet UI instead
  // of offering the OAuth2 login
  private def isWalletUiUsingAuth0()(implicit webDriver: WebDriverType): Boolean = {
    go to walletUiUrl
    eventually() {
      val oauth2Login = find(id("oidc-login-button")).isDefined
      val userNameLogin = find(id("user-id-field")).isDefined
      (oauth2Login || userNameLogin) shouldBe true withClue "wallet UI login page"
      oauth2Login
    }
  }

  private def onboardUserToValidatorWallet(user: GatewayUser)(implicit
      webDriver: WebDriverType
  ): Unit = {
    // The gateway only allocates parties for an existing ledger user, which the wallet onboarding creates
    clue(s"Onboarding ${user.name} to the validator wallet at $walletUiUrl") {
      user match {
        case Auth0GatewayUser(auth0User) =>
          completeAuth0LoginWithAuthorization(
            walletUiUrl,
            auth0User.email,
            auth0User.password,
            () =>
              (find(id("onboard-button")).isDefined || find(
                className("party-id")
              ).isDefined) shouldBe true withClue "wallet UI onboarding page",
          )
        case NoAuthGatewayUser(ledgerApiUser) =>
          go to walletUiUrl
          waitForQuery(id("user-id-field"))
          loginOnceConfirmedToBeAtUrl(ledgerApiUser)
      }
      onboardUserAfterLogin()
    }
  }

  override protected def loginToWalletGatewayInCurrentWindow()(implicit
      webDriver: WebDriverType
  ): Unit =
    gatewayUser.value match {
      case Auth0GatewayUser(auth0User) =>
        loginToWalletGatewayViaAuth0(auth0User.email, auth0User.password)
      case NoAuthGatewayUser(ledgerApiUser) =>
        clue(s"Logging in to the wallet gateway as $ledgerApiUser") {
          // Without auth, the gateway issues self-signed tokens for any ledger API user
          submitWalletGatewayLoginForm(Some((ledgerApiUser, noAuthClientSecret)))
          waitForGatewayPartiesPage()
        }
    }

  override def afterEach() = {
    try super.afterEach()
    finally {
      gatewayUser.foreach {
        case Auth0GatewayUser(auth0User) => auth0User.close()
        case NoAuthGatewayUser(_) => ()
      }
      gatewayUser = None
    }
  }

  override def environmentDefinition: SpliceEnvironmentDefinition =
    EnvironmentDefinition.svPreflightTopology(
      this.getClass.getSimpleName()
    )

  "run through the wallet gateway and portfolio UIs against the cluster validator" in { _ =>
    // The gateway is only enabled on some clusters (`walletGateway.enabled` in the cluster config)
    if (isWalletGatewayDeployed) {
      runThroughWalletGatewayAndPortfolio()
    } else {
      logger.info(s"No wallet gateway is deployed at $walletGatewayUrl, skipping")
    }
  }

  private def runThroughWalletGatewayAndPortfolio(): Unit = {
    val partyHint = s"wg-preflight-${Random.alphanumeric.take(8).mkString.toLowerCase}"

    withFrontEnd("wallet-gateway-user") { implicit webDriver =>
      val user: GatewayUser =
        if (isWalletUiUsingAuth0()) {
          Auth0GatewayUser(auth0.createUser())
        } else {
          // A fixed user, so that repeated runs against a long-lived cluster do not pile up users
          NoAuthGatewayUser(noAuthLedgerApiUser)
        }
      gatewayUser = Some(user)

      clue("Onboard the user to the validator through the wallet UI") {
        onboardUserToValidatorWallet(user)
      }

      val gatewayWindow = clue("Connect the portfolio to the wallet gateway") {
        go to s"${portfolioUrl}connect"
        connectPortfolioToWalletGateway()
      }

      clue("Create a primary wallet in the wallet gateway popup") {
        val partyId = createPrimaryParticipantWalletInGateway(gatewayWindow, partyHint)
        logger.info(s"Created wallet $partyId on the gateway")
        waitForPortfolioWallet(partyHint)
      }

      if (isDevNet) {
        clue("Tap through the portfolio and check the balance") {
          tapInPortfolio(BigDecimal(100), partyHint)
          assertPortfolioShowsPositiveBalance()
        }
      }

      loginAndLogoutFromWalletGateway()
    }
  }
}

object WalletGatewayPreflightIntegrationTestBase {
  // The user logging in to the validator's wallet UI and to the gateway
  sealed trait GatewayUser {
    def name: String
  }
  final case class Auth0GatewayUser(auth0User: Auth0User) extends GatewayUser {
    override def name: String = auth0User.email
  }
  // The user of a validator without auth: just a ledger API user ID
  final case class NoAuthGatewayUser(ledgerApiUser: String) extends GatewayUser {
    override def name: String = ledgerApiUser
  }

  // What the splice-participant and splice-validator Helm charts hardcode for `disableAuth`
  val noAuthClientSecret = "unsafe"
  val noAuthLedgerApiUser = "wg-preflight-user"
}

class WalletGatewayValidator1PreflightIntegrationTest
    extends WalletGatewayPreflightIntegrationTestBase {
  override protected val auth0 = auth0UtilFromEnvVars("dev")
  override protected def validatorName = "validator1"
}
