package uk.gov.nationalarchives.tdr.transfer.service.api.controllers

import cats.effect.IO
import org.http4s.HttpRoutes
import org.typelevel.log4cats.SelfAwareStructuredLogger
import sttp.tapir._
import sttp.tapir.json.circe._
import uk.gov.nationalarchives.tdr.transfer.service.api.auth.Authorisation.AuthorisationInput
import uk.gov.nationalarchives.tdr.transfer.service.api.auth.{AuthenticatedContext, Authorisation}
import uk.gov.nationalarchives.tdr.transfer.service.api.errors.BackendError
import uk.gov.nationalarchives.tdr.transfer.service.api.model.Common.TransferFunction.Management
import uk.gov.nationalarchives.tdr.transfer.service.services.management.TransferManagement

import java.util.UUID

class TransferManagementController(management: TransferManagement) extends BaseController {
  override val authorisation: Authorisation = Authorisation()

  private val ingestCompleteEndpoint = securedWithBearer.post
    .summary("Send ingest-complete events and tag BagIt packages for consignments")
    .in("admin" / "transfer" / "management" / "ingest-complete")
    .in(jsonBody[List[UUID]])

  def endpoints: List[Endpoint[String, List[UUID], BackendError, Unit, Any]] = List(ingestCompleteEndpoint.endpoint)

  override val routes: HttpRoutes[IO] = routesWithAuthorisation(
    ingestCompleteEndpoint,
    (ac: AuthenticatedContext, transferIds: List[UUID]) => authorisationFunc(AuthorisationInput(ac.token, transferIds.toSet, None, Management)),
    (token, ids: List[UUID]) => management.ingestComplete(token, ids).as(Right(()))
  )
}

object TransferManagementController {
  def apply()(implicit logger: SelfAwareStructuredLogger[IO]): TransferManagementController =
    new TransferManagementController(TransferManagement())
}
