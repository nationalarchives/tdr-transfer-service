package uk.gov.nationalarchives.tdr.transfer.service.api.controllers

import cats.effect.IO
import org.http4s.HttpRoutes
import org.typelevel.log4cats.SelfAwareStructuredLogger
import sttp.tapir._
import sttp.tapir.json.circe._
import sttp.tapir.server.PartialServerEndpoint
import uk.gov.nationalarchives.tdr.transfer.service.api.auth.Authorisation.AuthorisationInput
import uk.gov.nationalarchives.tdr.transfer.service.api.auth.{AuthenticatedContext, Authorisation}
import uk.gov.nationalarchives.tdr.transfer.service.api.controllers.TransferManagementController.IngestCompleteEndpointInput
import uk.gov.nationalarchives.tdr.transfer.service.api.errors.BackendError
import uk.gov.nationalarchives.tdr.transfer.service.api.model.Common.TransferFunction.Management
import uk.gov.nationalarchives.tdr.transfer.service.api.model.Common.{TransferFunction, TransferManagementFunction}
import uk.gov.nationalarchives.tdr.transfer.service.services.management.TransferManagement
import uk.gov.nationalarchives.tdr.transfer.service.services.management.TransferManagement.TransferManagementInput

import java.util.UUID

class TransferManagementController(management: TransferManagement, authorisationModule: Authorisation) extends BaseController {
  override val authorisation: Authorisation = authorisationModule

  private val ingestCompleteEndpoint: PartialServerEndpoint[String, AuthenticatedContext, IngestCompleteEndpointInput, BackendError, Unit, Any, IO] =
    securedWithTransferAdvisorBearer.post
      .summary("Send ingest-complete events and tag BagIt packages for consignments")
      .in("admin" / "transfer" / s"${TransferFunction.Management}" / s"${TransferManagementFunction.IngestComplete}")
      .in(jsonBody[IngestCompleteEndpointInput])

  def endpoints: List[Endpoint[String, IngestCompleteEndpointInput, BackendError, Unit, Any]] = List(ingestCompleteEndpoint.endpoint)

  override val routes: HttpRoutes[IO] = routesWithAuthorisation(
    ingestCompleteEndpoint,
    (ac: AuthenticatedContext, input: IngestCompleteEndpointInput) => authorisationFunc(AuthorisationInput(ac.token, input.toSet, None, Management)),
    (token, input: IngestCompleteEndpointInput) => management.result(TransferManagementInput(token, input))
  )
}

object TransferManagementController {
  type IngestCompleteEndpointInput = List[UUID]

  def apply()(implicit logger: SelfAwareStructuredLogger[IO]): TransferManagementController =
    new TransferManagementController(TransferManagement(), Authorisation())
}
