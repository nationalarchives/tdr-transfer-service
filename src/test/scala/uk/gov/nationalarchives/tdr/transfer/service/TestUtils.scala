package uk.gov.nationalarchives.tdr.transfer.service

import com.tngtech.keycloakmock.api.TokenConfig.aTokenConfig
import com.tngtech.keycloakmock.api.{KeycloakMock, ServerConfig}
import org.apache.pekko.http.scaladsl.model.headers.OAuth2BearerToken

import java.util.UUID

object TestUtils {
  private val tdrKeycloakMock: KeycloakMock = createServer("tdr", 8000)
  private val testKeycloakMock: KeycloakMock = createServer("test", 8001)

  val userId: UUID = UUID.fromString("4ab14990-ed63-4615-8336-56fbb9960300")
  val transferServiceUserId: UUID = UUID.fromString("f67d1337-cbd0-4fd1-9eac-611489e7113f")

  def validUserToken(
      userId: UUID = userId,
      body: Option[String] = Some("Code"),
      standardUser: String = "true",
      connectorForSharePointUser: String = "true",
      transferAdvisorUser: String = "false"
  ): OAuth2BearerToken = {
    val tokenBuilder = aTokenConfig()
      .withResourceRole("tdr", "tdr_user")
      .withClaim("user_id", userId)
      .withClaim("standard_user", standardUser)
      .withClaim("connector_for_sharepoint_user", connectorForSharePointUser)
      .withClaim("transfer_adviser", transferAdvisorUser)

    if (body.nonEmpty) {
      tokenBuilder.withClaim("bodies", java.util.Arrays.asList(body.get))
    } else {
      tokenBuilder.withClaim("bodies", java.util.Arrays.asList())
    }

    OAuth2BearerToken(tdrKeycloakMock.getAccessToken(tokenBuilder.build()))
  }

  def validUserTokenNoBodiesClaim(userId: UUID = userId): OAuth2BearerToken = {
    val tokenBuilder = aTokenConfig()
      .withResourceRole("tdr", "tdr_user")
      .withClaim("user_id", userId)
      .withClaim("standard_user", true)

    OAuth2BearerToken(tdrKeycloakMock.getAccessToken(tokenBuilder.build()))
  }

  def validClientToken(clientId: String = "tdr-transfer-service", role: String = "data-load"): OAuth2BearerToken =
    OAuth2BearerToken(
      tdrKeycloakMock.getAccessToken(
        aTokenConfig()
          .withResourceRole(clientId, role)
          .withClaim("user_id", transferServiceUserId)
          .build()
      )
    )

  def invalidToken: OAuth2BearerToken = OAuth2BearerToken(testKeycloakMock.getAccessToken(aTokenConfig().build))

  private def createServer(realm: String, port: Int): KeycloakMock = {
    val config = ServerConfig.aServerConfig().withPort(port).withDefaultRealm(realm).build()
    val mock: KeycloakMock = new KeycloakMock(config)
    mock.start()
    mock
  }
}
