package uk.gov.nationalarchives.tdr.transfer.service.api.auth

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import org.mockito.ArgumentMatchers.any
import org.scalatest.prop.{TableDrivenPropertyChecks, TableFor3, TableFor5}
import uk.gov.nationalarchives.tdr.common.utils.authorisation.{Allow, AuthorisationResult, ConsignmentAuthorisation, ConsignmentAuthorisationInput, Deny}
import uk.gov.nationalarchives.tdr.keycloak.Token
import uk.gov.nationalarchives.tdr.transfer.service.ApplicationConfig.{ConsignmentApi, ErrorMessagePatterns, FeatureAccessControls}
import uk.gov.nationalarchives.tdr.transfer.service.api.auth.Authorisation.AuthorisationInput
import uk.gov.nationalarchives.tdr.transfer.service.api.errors.AuthorisationError
import uk.gov.nationalarchives.tdr.transfer.service.api.model.Common.TransferFunction.{Errors, Load, Management, TransferFunction}
import uk.gov.nationalarchives.tdr.transfer.service.api.model.SourceSystem.SourceSystemEnum.{SharePoint, SourceSystem}
import uk.gov.nationalarchives.tdr.transfer.service.{ApplicationConfig, BaseSpec}

import java.util.UUID
import scala.jdk.CollectionConverters._

class AuthorisationSpec extends BaseSpec with TableDrivenPropertyChecks {
  val authModule: ConsignmentAuthorisation = mock[ConsignmentAuthorisation]
  val mockConsignmentApi: ConsignmentApi = mock[ApplicationConfig.ConsignmentApi]
  val mockErrorMessagePatterns: ErrorMessagePatterns = mock[ErrorMessagePatterns]
  val mockFeatureAccessControls: FeatureAccessControls = mock[FeatureAccessControls]
  val mockToken: Token = mock[Token]

  val authorisation: Authorisation = new Authorisation(authModule, mockFeatureAccessControls, mockErrorMessagePatterns)
  val consignmentId: UUID = UUID.fromString("6e3b76c4-1745-4467-8ac5-b4dd736e1b3e")
  val userId: UUID = UUID.fromString("4ab14990-ed63-4615-8336-56fbb9960300")

  when(mockConsignmentApi.url).thenReturn("someUrl")
  when(mockErrorMessagePatterns.consignmentAccessDenied).thenReturn("does not have access to consignment")
  when(mockErrorMessagePatterns.functionAccessDenied).thenReturn("access denied to transfer function")

  def expectedAccessDeniedError(transferFunction: TransferFunction) =
    s"User $userId access denied to transfer function: $transferFunction"
  val expectedConsignmentAccessDeniedError =
    s"User $userId does not have access to consignment: $consignmentId"

  val loadFunctionScenarios: TableFor5[Boolean, AuthorisationResult, Boolean, SourceSystem, Option[String]] = Table(
    ("connector for sharepoint user", "consignment access", "sharepoint upload  fac", "source system", "expected error message"),
    (true, Allow, false, SharePoint, None),
    (true, Allow, true, SharePoint, None),
    (true, Deny, false, SharePoint, Some(expectedConsignmentAccessDeniedError)),
    (true, Deny, true, SharePoint, Some(expectedConsignmentAccessDeniedError)),
    (false, Allow, false, SharePoint, None),
    (false, Allow, true, SharePoint, Some(expectedAccessDeniedError(Load))),
    (false, Deny, false, SharePoint, Some(expectedConsignmentAccessDeniedError)),
    (false, Deny, true, SharePoint, Some(expectedAccessDeniedError(Load)))
  )

  forAll(loadFunctionScenarios) {
    (
        isConnectorForSharePointUser,
        consignmentAccess,
        sharepointUploadFac,
        sourceSystem,
        expectedErrorMessage
    ) =>
      s"endpointAuthorisation with $sourceSystem" should
        s"provide correct response when: connector user $isConnectorForSharePointUser; consignment access: $consignmentAccess; SharePoint Upload FAC $sharepointUploadFac" in {
          when(mockToken.userId).thenReturn(userId)
          when(mockToken.isConnectorSharePointUser).thenReturn(isConnectorForSharePointUser)
          when(authModule.hasAccess(any[ConsignmentAuthorisationInput])).thenReturn(IO(consignmentAccess))
          when(mockFeatureAccessControls.sharePointUpload).thenReturn(sharepointUploadFac)

          if (expectedErrorMessage.nonEmpty) {
            val ex = intercept[AuthorisationError] {
              authorisation.endpointAuthorisation(AuthorisationInput(mockToken, Some(consignmentId).toSet, Some(sourceSystem), Load)).unsafeRunSync()
            }
            ex.message should include(expectedErrorMessage.get)
            ex.getClass shouldBe classOf[AuthorisationError]
          } else {
            noException shouldBe thrownBy {
              authorisation.endpointAuthorisation(AuthorisationInput(mockToken, Some(consignmentId).toSet, Some(sourceSystem), Load)).unsafeRunSync()
            }

          }
        }
  }

  val transferErrorsScenarios: TableFor3[Boolean, AuthorisationResult, Option[String]] = Table(
    ("transfer errors fac", "consignment access", "expected error message"),
    (false, Allow, None),
    (false, Deny, Some(expectedConsignmentAccessDeniedError)),
    (true, Allow, Some(expectedAccessDeniedError(Errors))),
    (true, Deny, Some(expectedAccessDeniedError(Errors)))
  )

  forAll(transferErrorsScenarios) {
    (
        transferErrorsFac,
        consignmentAccess,
        expectedErrorMessage
    ) =>
      s"endpointAuthorisation" should
        s"provide correct response when: transfer errors fac $transferErrorsFac; consignment access: $consignmentAccess" in {
          when(mockToken.userId).thenReturn(userId)
          when(authModule.hasAccess(any[ConsignmentAuthorisationInput])).thenReturn(IO(consignmentAccess))
          when(mockFeatureAccessControls.transferErrors).thenReturn(transferErrorsFac)

          if (expectedErrorMessage.nonEmpty) {
            val ex = intercept[AuthorisationError] {
              authorisation.endpointAuthorisation(AuthorisationInput(mockToken, Some(consignmentId).toSet, None, Errors)).unsafeRunSync()
            }
            ex.message should include(expectedErrorMessage.get)
            ex.getClass shouldBe classOf[AuthorisationError]
          } else {
            noException shouldBe thrownBy {
              authorisation.endpointAuthorisation(AuthorisationInput(mockToken, Some(consignmentId).toSet, None, Errors)).unsafeRunSync()
            }
          }
        }
  }

  "management authorisation" should "check access for users without the data load access role" in {
    val auth = mock[ConsignmentAuthorisation]
    val token = mock[Token]
    when(token.transferServiceRoles).thenReturn(Set.empty)
    when(token.userId).thenReturn(userId)
    when(auth.hasAccess(any[ConsignmentAuthorisationInput])).thenReturn(IO.pure(Deny))
    val service = new Authorisation(auth, mockFeatureAccessControls, mockErrorMessagePatterns)
    val ex = intercept[AuthorisationError] {
      service.endpointAuthorisation(AuthorisationInput(token, Set(consignmentId), None, Management)).unsafeRunSync()
    }
    ex.message should include(expectedConsignmentAccessDeniedError)
    verify(auth).hasAccess(any[ConsignmentAuthorisationInput])
  }

  it should "check every transfer ID for a caller with the data load access role" in {
    val auth = mock[ConsignmentAuthorisation]
    val token = mock[Token]
    when(token.transferServiceRoles).thenReturn(Set("data_load_access"))
    when(auth.hasAccess(any[ConsignmentAuthorisationInput])).thenReturn(IO.pure(Allow))
    val service = new Authorisation(auth, mockFeatureAccessControls, mockErrorMessagePatterns)
    val ids = (1 to 10).map(_ => UUID.randomUUID()).toSet
    service.endpointAuthorisation(AuthorisationInput(token, ids, None, Management)).unsafeRunSync()
    val captured = org.mockito.ArgumentCaptor.forClass(classOf[ConsignmentAuthorisationInput])
    verify(auth, times(10)).hasAccess(captured.capture())
    captured.getAllValues.asScala.map(_.consignmentId).toSet shouldBe ids
  }

  it should "enforce the transfer ID limit before checking access" in {
    val auth = mock[ConsignmentAuthorisation]
    val token = mock[Token]
    when(token.transferServiceRoles).thenReturn(Set("data_load_access"))
    val service = new Authorisation(auth, mockFeatureAccessControls, mockErrorMessagePatterns)
    val ids = (1 to 11).map(_ => UUID.randomUUID()).toSet
    intercept[IllegalArgumentException] {
      service.endpointAuthorisation(AuthorisationInput(token, ids, None, Management)).unsafeRunSync()
    }.getMessage shouldBe "A maximum of 10 transfer IDs is allowed"
    verify(auth, never).hasAccess(any[ConsignmentAuthorisationInput])
  }
}
