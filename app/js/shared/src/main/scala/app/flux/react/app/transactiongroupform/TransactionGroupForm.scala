package app.flux.react.app.transactiongroupform

import org.scalajs.dom.console
import scala.scalajs.js
import org.scalajs.dom.raw.ClipboardEvent
import app.common.money.Currency
import app.common.money.CurrencyValueManager
import app.common.money.DatedMoney
import app.common.money.ReferenceMoney
import app.common.AttachmentFormatting
import app.flux.action.AppActions
import app.flux.react.app.transactiongroupform.TotalFlowRestrictionInput.TotalFlowRestriction
import app.flux.react.app.transactionviews.Liquidation
import app.flux.router.AppPages
import app.flux.router.AppPages.PopupEditorPage
import app.flux.stores.entries.AccountPair
import app.flux.stores.entries.factories.LiquidationEntriesStoreFactory
import app.flux.stores.AttachmentStore
import app.models.access.AppJsEntityAccess
import app.models.accounting.Transaction
import app.models.accounting.TransactionGroup
import app.models.accounting.config.Account
import app.models.accounting.config.Category
import app.models.accounting.config.Config
import app.models.accounting.config.MoneyReservoir
import app.models.accounting.Transaction.Attachment
import app.models.user.User
import hydro.common.BrowserUtils
import hydro.common.I18n
import hydro.common.JsLoggingUtils.LogExceptionsCallback
import hydro.common.JsLoggingUtils.LogExceptionsFuture
import hydro.common.JsLoggingUtils.logExceptions
import hydro.common.time.Clock
import hydro.common.time.JavaTimeImplicits._
import hydro.common.time.LocalDateTime
import hydro.common.time.LocalDateTimes
import hydro.common.ScalaUtils.ifThenOption
import hydro.flux.action.Dispatcher
import hydro.flux.react.uielements.Bootstrap
import hydro.flux.react.uielements.Bootstrap.Variant
import hydro.flux.react.ReactVdomUtils.<<
import hydro.flux.react.ReactVdomUtils.^^
import hydro.flux.react.uielements.PageHeader
import hydro.flux.react.uielements.WaitForFuture
import hydro.flux.react.HydroReactComponent
import hydro.flux.react.uielements.Bootstrap.Size
import hydro.flux.router.RouterContext
import japgolly.scalajs.react._
import japgolly.scalajs.react.vdom
import japgolly.scalajs.react.vdom.all.EmptyVdom
import japgolly.scalajs.react.vdom.html_<^._
import org.scalajs.dom
import org.scalajs.dom.raw.FileReader
import org.scalajs.dom.raw.FileList

import scala.async.Async.async
import scala.async.Async.await
import scala.collection.immutable.Seq
import scala.collection.mutable
import scala.concurrent.Future
import scala.scalajs.concurrent.JSExecutionContext.Implicits.queue
import scala.scalajs.js.typedarray.ArrayBuffer
import scala.util.Failure
import scala.util.Success

final class TransactionGroupForm(implicit
    i18n: I18n,
    clock: Clock,
    accountingConfig: Config,
    user: User,
    entityAccess: AppJsEntityAccess,
    currencyValueManager: CurrencyValueManager,
    dispatcher: Dispatcher,
    transactionPanel: TransactionPanel,
    addTransactionPanel: AddTransactionPanel,
    totalFlowInput: TotalFlowInput,
    totalFlowRestrictionInput: TotalFlowRestrictionInput,
    liquidationEntriesStoreFactory: LiquidationEntriesStoreFactory,
    pageHeader: PageHeader,
    attachmentStore: AttachmentStore,
) extends HydroReactComponent {

  private val waitForFuture = new WaitForFuture[Props]

  // **************** API ****************//
  def forCreate(router: RouterContext): VdomElement = {
    forCreate(TransactionGroup.Partial.withSingleEmptyTransaction, router)
  }

  def forEdit(transactionGroupId: Long, router: RouterContext): VdomElement =
    create(async {
      val group = await(entityAccess.newQuery[TransactionGroup]().findById(transactionGroupId))
      val transactions = await(group.transactions)

      Props(
        operationMeta = OperationMeta.Edit(group, transactions),
        groupPartial = TransactionGroup.Partial.from(group, transactions),
        router = router,
      )
    })

  def forCreateFromCopy(transactionGroupId: Long, router: RouterContext): VdomElement = {
    def clearedUncopyableFields(groupPartial: TransactionGroup.Partial): TransactionGroup.Partial = {
      val clearedTransactions = for (transaction <- groupPartial.transactions) yield {
        Transaction.Partial(
          beneficiary = transaction.beneficiary,
          moneyReservoir = transaction.moneyReservoir,
          category = transaction.category,
          description = transaction.description,
          flowInCents = transaction.flowInCents,
          detailDescription = transaction.detailDescription,
          tags = transaction.tags,
        )
      }

      TransactionGroup.Partial(
        transactions = clearedTransactions,
        zeroSum = groupPartial.zeroSum,
      )
    }

    create(async {
      val group = await(entityAccess.newQuery[TransactionGroup]().findById(transactionGroupId))
      val transactions = await(group.transactions)

      Props(
        operationMeta = OperationMeta.AddNew,
        groupPartial = clearedUncopyableFields(TransactionGroup.Partial.from(group, transactions)),
        router = router,
      )
    })
  }

  def forReservoir(reservoirCode: String, router: RouterContext): VdomElement = {
    val reservoir = accountingConfig.moneyReservoir(reservoirCode)
    forCreate(
      TransactionGroup.Partial(
        Seq(
          Transaction.Partial.from(
            beneficiary = reservoir.owner,
            moneyReservoir = reservoir,
          )
        )
      ),
      router,
    )
  }

  def forTemplate(templateCode: String, router: RouterContext): VdomElement = {
    val template = accountingConfig.templateWithCode(templateCode)
    // If this user is not associated with an account, it should not see any templates.
    val userAccount = accountingConfig.accountOf(user).get
    forCreate(template.toPartial(userAccount), router)
  }

  def forRepayment(accountCode1: String, accountCode2: String, router: RouterContext): VdomElement = {
    val account1 = accountingConfig.accounts(accountCode1)
    val account2 = accountingConfig.accounts(accountCode2)

    forCreate(
      TransactionGroup.Partial(
        Seq(
          Transaction.Partial.from(
            beneficiary = account1,
            moneyReservoir = account1.defaultElectronicReservoir,
            category = accountingConfig.constants.accountingCategory,
            description = accountingConfig.constants.liquidationDescription,
          ),
          Transaction.Partial.from(
            beneficiary = account1,
            moneyReservoir = account2.defaultElectronicReservoir,
            category = accountingConfig.constants.accountingCategory,
            description = accountingConfig.constants.liquidationDescription,
          ),
        ),
        zeroSum = true,
      ),
      router,
    )
  }

  def forLiquidationSimplification(router: RouterContext): VdomElement =
    create(async {
      def props(groupPartial: TransactionGroup.Partial): Props =
        Props(
          operationMeta = OperationMeta.AddNew,
          groupPartial = groupPartial,
          router = router,
        )
      val commonAccount = accountingConfig.constants.commonAccount

      val pairToDebt: Map[AccountPair, Option[ReferenceMoney]] =
        await(Future.sequence(for {
          (account1, i1) <- accountingConfig.personallySortedAccounts.zipWithIndex
          (account2, i2) <- accountingConfig.personallySortedAccounts.zipWithIndex
          accountPair <- Some(AccountPair(account1, account2))
          if i1 < i2 && !accountPair.toSet.contains(commonAccount)
        } yield {
          val stateFuture =
            liquidationEntriesStoreFactory.get(accountPair, Liquidation.minNumEntriesPerPair).stateFuture
          stateFuture.map { state =>
            accountPair -> state.entries.lastOption.map(_.entry.debt)
          }
        })).toMap

      val filteredPairToDebt = (for {
        (accountPair, maybeDebt) <- pairToDebt
        debt <- maybeDebt
        if debt.nonZero
      } yield accountPair -> debt).toMap

      if (filteredPairToDebt.nonEmpty) {
        def partial(
            title: String,
            beneficiary: Account,
            reservoirAccount: Account,
            flow: ReferenceMoney,
        ): Transaction.Partial =
          Transaction.Partial(
            beneficiary = Some(beneficiary),
            moneyReservoir = Some(reservoirAccount.defaultElectronicReservoir),
            category = Some(accountingConfig.constants.accountingCategory),
            description = title,
            flowInCents = flow.cents,
          )

        val partialTransactions = for {
          (AccountPair(account1, account2), debt) <- filteredPairToDebt.toVector
          transaction <- {
            val title = i18n("app.liquidation-simplification", account1.veryShortName, account2.veryShortName)
            Seq(
              partial(title, beneficiary = commonAccount, reservoirAccount = account1, flow = debt),
              partial(title, beneficiary = account1, reservoirAccount = account1, flow = -debt),
              partial(title, beneficiary = commonAccount, reservoirAccount = account2, flow = -debt),
              partial(title, beneficiary = account1, reservoirAccount = account2, flow = debt),
            )
          }
        } yield transaction

        props(TransactionGroup.Partial(transactions = partialTransactions, zeroSum = true))
      } else {
        props(TransactionGroup.Partial.withSingleEmptyTransaction)
      }
    })

  def forCreate(
      transactionGroupPartial: TransactionGroup.Partial,
      router: RouterContext,
  ): VdomElement = {
    create(
      Props(
        operationMeta = OperationMeta.AddNew,
        groupPartial = transactionGroupPartial,
        router = router,
      )
    )
  }

  // **************** Private helper methods ****************//
  private def create(props: Props): VdomElement = create(Future.successful(props))
  private def create(propsFuture: Future[Props]): VdomElement = {
    waitForFuture(futureInput = propsFuture) { props =>
      component.withKey(props.operationMeta.toString).apply(props)
    }
  }

  // **************** Implementation of HydroReactComponent methods ****************//
  override protected val config = ComponentConfig(
    backendConstructor = new Backend(_),
    initialStateFromProps = props => {
      val numberOfTransactions = props.groupPartial.transactions.length
      val totalFlowRestriction = props.groupPartial match {
        case partial if partial.zeroSum => TotalFlowRestriction.ZeroSum
        case _                          => TotalFlowRestriction.AnyTotal
      }
      val initialFlows = for (t <- props.groupPartial.transactions) yield {
        DatedMoney(
          cents = t.flowInCents,
          currency = t.moneyReservoir.map(_.currency) getOrElse Currency.default,
          date = t.transactionDate getOrElse LocalDateTimes.toStartOfDay(clock.now),
        ).exchangedForReferenceCurrency()
      }
      val initialTotalFlow =
        if (totalFlowRestriction == TotalFlowRestriction.ZeroSum) ReferenceMoney(0)
        else initialFlows.sum
      val initialTotalFlowExceptLast = initialFlows.dropRight(1).sum
      State(
        panelIndices = 0 until numberOfTransactions,
        flowFractions = (0 until numberOfTransactions).map(_ => 0.0),
        nextPanelIndex = numberOfTransactions,
        // The following fields are refreshed by onFormChange() when the component is mounted
        foreignCurrency = None,
        foreignCurrencyDate = None,
        totalFlowRestriction = totalFlowRestriction,
        totalFlow = initialTotalFlow,
        totalFlowExceptLast = initialTotalFlowExceptLast,
        attachments = props.groupPartial.transactions.flatMap(t => t.attachments).distinct,
        attachmentsPendingUpload = Seq(),
      )
    },
  )

  // **************** Implementation of HydroReactComponent types ****************//
  protected case class Props(
      operationMeta: OperationMeta,
      groupPartial: TransactionGroup.Partial,
      router: RouterContext,
  )

  /**
   * @param foreignCurrency Any foreign currency of any of the selected money reservoirs. If there are multiple,
   *                        this can by any of these.
   */
  protected case class State(
      panelIndices: Seq[Int],
      flowFractions: Seq[Double],
      nextPanelIndex: Int,
      showErrorMessages: Boolean = false,
      globalErrorMessage: Option[String] = None,
      foreignCurrency: Option[Currency],
      foreignCurrencyDate: Option[LocalDateTime],
      totalFlowRestriction: TotalFlowRestriction,
      totalFlow: ReferenceMoney,
      totalFlowExceptLast: ReferenceMoney,
      attachments: Seq[Attachment],
      attachmentsPendingUpload: Seq[State.AttachmentPendingUpload],
  ) {
    def plusPanel(panelRef: Int => transactionPanel.Reference): State = {
      copy(
        panelIndices = panelIndices :+ nextPanelIndex,
        flowFractions = flowFractions :+ 0.0,
        nextPanelIndex = nextPanelIndex + 1,
      ).withRefreshedDerivedFields(panelRef)
    }

    def minusPanelIndex(index: Int, panelRef: Int => transactionPanel.Reference): State = {
      require(panelIndices.size > 1, "Cannot remove the only transaction panel")
      val newPanelIndices = panelIndices.filter(_ != index)
      var newState = copy(panelIndices = newPanelIndices)
      if (newPanelIndices.size == 1 && totalFlowRestriction == TotalFlowRestriction.ZeroSum) {
        newState = newState.copy(totalFlowRestriction = TotalFlowRestriction.AnyTotal)
      }
      newState.withRefreshedDerivedFields(panelRef)
    }

    def movePanel(fromPosition: Int, toPosition: Int, panelRef: Int => transactionPanel.Reference): State = {
      require(fromPosition >= 0 && fromPosition < panelIndices.size)
      require(toPosition >= 0 && toPosition < panelIndices.size)
      val panelToMove = panelIndices(fromPosition)
      val withoutPanel = panelIndices.take(fromPosition) ++ panelIndices.drop(fromPosition + 1)
      val newPanelIndices =
        withoutPanel.take(toPosition) ++ Seq(panelToMove) ++ withoutPanel.drop(toPosition)
      copy(panelIndices = newPanelIndices).withRefreshedDerivedFields(panelRef)
    }

    def withRefreshedDerivedFields(panelRef: Int => transactionPanel.Reference): State = {
      val datedMoneys = for (panelIndex <- panelIndices) yield {
        panelRef(panelIndex).apply().flowValueOrDefault
      }
      val flows = datedMoneys.map(_.exchangedForReferenceCurrency())
      val foreignDatedMoney = datedMoneys.find(_.currency.isForeign)

      val sumOfFlow = flows.sum
      var newState = copy(
        foreignCurrency = foreignDatedMoney.map(_.currency),
        foreignCurrencyDate = foreignDatedMoney.map(_.date),
        totalFlowExceptLast = flows.dropRight(1).sum,
        flowFractions = flows.map(flow => if (sumOfFlow.isZero) 0.0 else flow.toDouble / sumOfFlow.toDouble),
      )
      if (newState.totalFlowRestriction == TotalFlowRestriction.AnyTotal) {
        newState = newState.copy(totalFlow = sumOfFlow)
      }
      newState
    }

    def containsAttachment(pendingAttachment: State.AttachmentPendingUpload): Boolean = {
      attachmentsPendingUpload.contains(pendingAttachment) || attachments.exists(a =>
        pendingAttachment.toAttachment(a.contentHash) == a
      )
    }
  }
  protected object State {
    case class AttachmentPendingUpload(filename: String, fileType: String, fileSizeBytes: Int) {
      def toAttachment(hash: String): Attachment = {
        Attachment(
          filename = filename,
          contentHash = hash,
          fileType = fileType,
          fileSizeBytes = fileSizeBytes,
        )
      }
    }
  }

  protected class Backend($ : BackendScope[Props, State])
      extends BackendBase($)
      with DidMount
      with WillUnmount {

    private val _panelRefs: mutable.Buffer[transactionPanel.Reference] =
      mutable.Buffer(transactionPanel.ref())

    private var isMounted: Boolean = false
    private var uploadGeneration: Int = 0
    private var initialFormValues: Option[FormValues] = None

    private val onPasteEventListener: js.Function1[ClipboardEvent, Unit] = e => onPasteEvent(e)
    private val onKeyDownEventListener: js.Function1[dom.KeyboardEvent, Unit] = e =>
      logExceptions {
        if (!e.defaultPrevented) {
          val isEscape = e.key == "Escape" || e.keyCode == 27
          val isPrimaryCtrl =
            if (BrowserUtils.isMacOsX) e.metaKey || e.ctrlKey else e.ctrlKey && !e.metaKey
          val isCtrlEnter =
            isPrimaryCtrl && !e.altKey && !e.shiftKey && (e.key == "Enter" || e.keyCode == 13)
          if (isEscape) {
            if (hasUnsavedChanges && !dom.window.confirm(i18n("app.confirm-close-unsaved-changes"))) {
              e.preventDefault()
              e.stopImmediatePropagation()
            }
          } else if (isCtrlEnter) {
            e.preventDefault()
            e.stopImmediatePropagation()
            submitForm(redirectOnSuccess = true)
          }
        }
      }
    private val onBeforeUnloadEventListener: js.Function1[dom.BeforeUnloadEvent, Unit] = e =>
      logExceptions {
        if (hasUnsavedChanges) {
          e.preventDefault()
          e.asInstanceOf[js.Dynamic].returnValue = ""
        }
      }

    override def didMount(props: Props, state: State): Callback = {
      isMounted = true
      dom.window.addEventListener("paste", onPasteEventListener)
      dom.document.addEventListener("keydown", onKeyDownEventListener, useCapture = true)
      dom.window.addEventListener("beforeunload", onBeforeUnloadEventListener)
      onFormChange()
      initialFormValues = Some(currentFormValues($.state.runNow()))
      Callback.empty
    }

    override def willUnmount(props: Props, state: State): Callback = {
      isMounted = false
      dom.window.removeEventListener("paste", onPasteEventListener)
      dom.document.removeEventListener("keydown", onKeyDownEventListener, useCapture = true)
      dom.window.removeEventListener("beforeunload", onBeforeUnloadEventListener)
      Callback.empty
    }

    override def render(props: Props, state: State): VdomElement = logExceptions {
      implicit val router = props.router
      <.div(
        ^.className := "transaction-group-form",
        ^.onDragOver ==> { e: ReactDragEvent => e.preventDefaultCB },
        ^.onDragEnter ==> { e: ReactDragEvent => e.preventDefaultCB },
        ^.onDrop ==> { e: ReactDragEvent =>
          e.preventDefaultCB >> Callback { handleFiles(e.dataTransfer.files) }
        },
        Bootstrap.Row(
          Bootstrap.Col(lg = 12)(
            pageHeader.withExtension(router.currentPage)(
              Bootstrap.Button(tag = <.label)(
                ^.marginRight := "5px",
                Bootstrap.Glyphicon("paperclip"),
                <.input(
                  ^.`type` := "file",
                  ^.multiple := true,
                  ^.display := "none",
                  ^.onChange ==> { (e: ReactEventFromInput) =>
                    val input = e.target.asInstanceOf[dom.html.Input]
                    Callback {
                      handleFiles(input.files)
                      input.value = ""
                    }
                  },
                ),
              ),
              <<.ifThen(props.operationMeta.isInstanceOf[OperationMeta.Edit]) {
                <.span(
                  Bootstrap.Button(tag = <.a)(
                    ^.className := "delete-button",
                    Bootstrap.FontAwesomeIcon("trash-o"),
                    " ",
                    i18n("app.delete"),
                    ^.onClick --> onDelete,
                  ),
                  " ",
                  Bootstrap.Button(tag = <.a)(
                    Bootstrap.FontAwesomeIcon("copy"),
                    ^.onClick --> onCopy,
                  ),
                )
              },
              <.span(
                ^.className := "total-transaction-flow-box",
                totalFlowInput(
                  forceValue =
                    if (state.totalFlowRestriction == TotalFlowRestriction.ChooseTotal) None
                    else Some(state.totalFlow),
                  foreignCurrency = state.foreignCurrency,
                  exchangeRateDate = state.foreignCurrencyDate,
                  onChange = updateTotalFlow,
                ),
                totalFlowRestrictionInput(
                  value = state.totalFlowRestriction,
                  allowZeroSum = state.panelIndices.size > 1,
                  onChange = updateTotalFlowRestriction,
                ),
              ),
            )
          )
        ),
        ^^.ifDefined(state.globalErrorMessage) { errorMessage =>
          Bootstrap.Alert(Variant.danger)(
            errorMessage
          )
        },
        <<.ifThen(state.attachments.nonEmpty || state.attachmentsPendingUpload.nonEmpty) {
          val originalAttachments = props.operationMeta match {
            case OperationMeta.Edit(_, originalTransactions) =>
              Some(originalTransactions.flatMap(_.attachments).toSet)
            case OperationMeta.AddNew => None
          }
          <.div(
            ^.className := "attachments", {
              for (attachment <- state.attachments) yield {
                val isNewInEditMode = originalAttachments.exists(!_.contains(attachment))
                attachmentDiv(
                  attachment.filename,
                  attachment.fileSizeBytes,
                  attachment,
                  highlightChanged = isNewInEditMode,
                )
              }
            }.toVdomArray, {
              for (attachment <- state.attachmentsPendingUpload)
                yield attachmentDiv(
                  attachment.filename,
                  attachment.fileSizeBytes,
                  highlightChanged = originalAttachments.isDefined,
                )
            }.toVdomArray,
          )
        },
        Bootstrap.FormHorizontal(
          ^.key := "main-form",
          ^.encType := "multipart/form-data",
          Bootstrap.Row(
            Bootstrap.Col(lg = 12)(
              <.div(
                ^.className := "transaction-panels-grid",
                (for ((panelIndex, i) <- state.panelIndices.zipWithIndex) yield {
                  val firstPanel = panelIndex == state.panelIndices.head
                  val lastPanel = panelIndex == state.panelIndices.last
                  val transactionPartial = props.groupPartial.transactions match {
                    case transactions if panelIndex < transactions.size =>
                      transactions.apply(panelIndex)
                    case _ => Transaction.Partial.empty
                  }
                  val originalTransaction = props.operationMeta match {
                    case OperationMeta.Edit(_, transactions) if panelIndex < transactions.size =>
                      Some(transactions(panelIndex))
                    case _ => None
                  }
                  val isNewInEditMode =
                    props.operationMeta.isInstanceOf[OperationMeta.Edit] && originalTransaction.isEmpty
                  transactionPanel(
                    key = panelIndex,
                    ref = panelRef(panelIndex),
                    title = i18n("app.transaction") + " " + (i + 1),
                    defaultValues = transactionPartial,
                    originalTransaction = originalTransaction,
                    isNewInEditMode = isNewInEditMode,
                    forceFlowValue = if (lastPanel && state.totalFlowRestriction.userSetsTotal) {
                      Some(state.totalFlow - state.totalFlowExceptLast)
                    } else {
                      None
                    },
                    fractionToShow = ifThenOption(
                      state.panelIndices.size >= 2 && !state.foreignCurrency.isDefined && !state.totalFlow.isZero
                    ) {
                      state.flowFractions(i)
                    },
                    showErrorMessages = state.showErrorMessages,
                    defaultPanel =
                      if (firstPanel) None else Some(panelRef(panelIndex = state.panelIndices.head)()),
                    focusOnMount = firstPanel,
                    showMoveButtons = state.panelIndices.size > 1,
                    moveLeftCallback = if (i > 0) Some(moveTransactionPanel(i, i - 1)) else None,
                    moveRightCallback =
                      if (i < state.panelIndices.size - 1) Some(moveTransactionPanel(i, i + 1)) else None,
                    closeButtonCallback =
                      if (state.panelIndices.size <= 1) None else Some(removeTransactionPanel(panelIndex)),
                    onFormChange = this.onFormChange _,
                  )
                }).toVdomArray,
                addTransactionPanel(onClick = addTransactionPanelCallback),
              )
            ),
            Bootstrap.FormGroup(
              Bootstrap.Col(sm = 10, smOffset = 2)(
                Bootstrap.Button(tpe = "submit")(
                  ^.disabled := state.attachmentsPendingUpload.nonEmpty,
                  ^.onClick ==> onSubmit(redirectOnSuccess = true),
                  i18n("app.submit"),
                ),
                " ",
                <<.ifThen(props.operationMeta == OperationMeta.AddNew) {
                  Bootstrap.Button()(
                    ^.disabled := state.attachmentsPendingUpload.nonEmpty,
                    ^.onClick ==> onSubmit(redirectOnSuccess = false),
                    i18n("app.submit-and-create"),
                  )
                },
              )
            ),
          ),
        ),
      )
    }

    private def attachmentDiv(
        filename: String,
        fileSizeBytes: Int,
        attachment: Attachment = null,
        highlightChanged: Boolean = false,
    ): VdomTag = {
      <.div(
        ^.key := s"$filename/$fileSizeBytes/${Option(attachment).hashCode()}",
        ^.className := (if (highlightChanged) "attachment value-has-changed" else "attachment"),
        (if (attachment == null) {
           EmptyVdom
         } else {
           <.a(
             ^.href := AttachmentFormatting.getUrl(attachment),
             ^.target := "_blank",
           )
         }).apply(
          Bootstrap.Glyphicon("paperclip"),
          <.label(s"$filename (${AttachmentFormatting.formatBytes(fileSizeBytes)})"),
        ),
        if (attachment == null) {
          Bootstrap.FontAwesomeIcon("circle-o-notch", "spin")
        } else {
          Bootstrap.Button(Variant.default, Size.xs)(
            ^.onClick --> $.modState(state =>
              state.copy(attachments = state.attachments.filter(_ != attachment))
            ),
            Bootstrap.FontAwesomeIcon("trash-o"),
          )
        },
      )
    }

    private def onPasteEvent(event: ClipboardEvent): Unit = {
      val files = event.clipboardData.files
      if (files != null && files.length > 0) {
        event.preventDefault()
        handleFiles(files)
      }
    }

    private def handleFiles(files: FileList): Unit = {
      for (i <- 0 until files.length) {
        val file = files(i)

        val attachmentPendingUpload = State.AttachmentPendingUpload(
          filename = file.name,
          fileType = file.`type`,
          fileSizeBytes = file.size.toInt,
        )

        if (! $.state.runNow().containsAttachment(attachmentPendingUpload)) {
          $.modState(state =>
            state.copy(attachmentsPendingUpload = state.attachmentsPendingUpload :+ attachmentPendingUpload)
          ).runNow()

          val generation = uploadGeneration
          val fileReader = new FileReader()
          fileReader.onload = e => {
            if (isMounted && uploadGeneration == generation) {
              val result = fileReader.result.asInstanceOf[ArrayBuffer]
              attachmentStore.storeFileAndReturnHash(result).onComplete {
                case Success(hash) =>
                  if (isMounted && uploadGeneration == generation) {
                    $.modState { state =>
                      val remainingPending =
                        state.attachmentsPendingUpload.filter(_ != attachmentPendingUpload)
                      val clearedError =
                        if (
                          remainingPending.isEmpty &&
                          state.globalErrorMessage.contains(i18n("app.error.attachmentsStillUploading"))
                        ) None
                        else state.globalErrorMessage
                      state.copy(
                        attachmentsPendingUpload = remainingPending,
                        attachments = state.attachments :+ attachmentPendingUpload.toAttachment(hash),
                        globalErrorMessage = clearedError,
                      )
                    }.runNow()
                  }

                case Failure(exception) =>
                  exception.printStackTrace()
                  if (isMounted && uploadGeneration == generation) {
                    $.modState(state =>
                      state.copy(
                        globalErrorMessage = Some(s"Failed to upload attachment: ${file.name}"),
                        attachmentsPendingUpload =
                          state.attachmentsPendingUpload.filter(_ != attachmentPendingUpload),
                      )
                    ).runNow()
                  }
              }
            }
          }
          fileReader.readAsArrayBuffer(file)
        }
      }
    }

    private def panelRef(panelIndex: Int): transactionPanel.Reference = {
      while (panelIndex >= _panelRefs.size) {
        _panelRefs += transactionPanel.ref()
      }
      _panelRefs(panelIndex)
    }

    private val addTransactionPanelCallback: Callback = LogExceptionsCallback {
      $.modState(state => logExceptions(state.plusPanel(panelRef))).runNow()
      LogExceptionsFuture(onFormChange()) // Make sure the state is updated after this
    }

    private def removeTransactionPanel(index: Int): Callback = LogExceptionsCallback {
      $.modState(state => logExceptions(state.minusPanelIndex(index, panelRef))).runNow()
      LogExceptionsFuture(onFormChange()) // Make sure the state is updated after this
    }

    private def moveTransactionPanel(fromPosition: Int, toPosition: Int): Callback = LogExceptionsCallback {
      $.modState(state => logExceptions(state.movePanel(fromPosition, toPosition, panelRef))).runNow()
      LogExceptionsFuture(onFormChange()) // Make sure the state is updated after this
    }

    private def updateTotalFlow(totalFlow: ReferenceMoney): Unit = {
      $.modState(_.copy(totalFlow = totalFlow)).runNow()
    }

    private def updateTotalFlowRestriction(totalFlowRestriction: TotalFlowRestriction): Unit = {
      $.modState(state =>
        logExceptions {
          var newState = state.copy(totalFlowRestriction = totalFlowRestriction)
          if (totalFlowRestriction == TotalFlowRestriction.ZeroSum) {
            newState = newState.copy(totalFlow = ReferenceMoney(0))
          }
          newState
        }
      ).runNow()
    }

    def onFormChange(): Unit = {
      $.modState(state => logExceptions(state.withRefreshedDerivedFields(panelRef))).runNow()
    }

    private def onSubmit(redirectOnSuccess: Boolean)(e: ReactEventFromInput): Callback =
      LogExceptionsCallback {
        e.preventDefault()
        submitForm(redirectOnSuccess)
      }

    private def submitForm(redirectOnSuccess: Boolean): Unit = {
      val props = $.props.runNow()

      def getErrorMessage(datas: Seq[transactionPanel.Data], state: State): Option[String] = {
        def invalidMoneyReservoirsError: Option[String] = {
          val containsEmptyReservoirCodes = datas.exists(_.moneyReservoir.isNullReservoir)
          val allReservoirCodesAreEmpty = datas.forall(_.moneyReservoir.isNullReservoir)

          datas.size match {
            case 0                                => throw new AssertionError("Should not be possible")
            case 1 if containsEmptyReservoirCodes => Some(i18n("app.error.noReservoir.atLeast2"))
            case _ =>
              if (containsEmptyReservoirCodes) {
                if (allReservoirCodesAreEmpty) {
                  if (state.totalFlow.isZero) {
                    None
                  } else {
                    Some(i18n("app.error.noReservoir.zeroSum"))
                  }
                } else {
                  Some(i18n("app.error.noReservoir.notAllTheSame"))
                }
              } else {
                None
              }
          }
        }

        // Don't allow future transactions in a foreign currency because we don't know what the exchange rate
        // to the default currency will be. Future fluctuations might break the immutability of the conversion.
        def noFutureForeignTransactionsError: Option[String] = {
          val futureForeignTransactionsExist = datas.exists { data =>
            val foreignCurrency = data.moneyReservoir.currency.isForeign
            val dateInFuture = data.transactionDate > clock.now
            foreignCurrency && dateInFuture
          }
          if (futureForeignTransactionsExist) {
            Some(i18n("app.error.foreignReservoirInFuture"))
          } else {
            None
          }
        }
        def attachmentsUploadingError: Option[String] = {
          if (state.attachmentsPendingUpload.nonEmpty) {
            Some(i18n("app.error.attachmentsStillUploading"))
          } else {
            None
          }
        }
        attachmentsUploadingError orElse invalidMoneyReservoirsError orElse noFutureForeignTransactionsError
      }

      def submitValid(datas: Seq[transactionPanel.Data], state: State) = {
        def transactionsWithoutIdProvider(group: TransactionGroup, issuerId: Option[Long] = None) = {
          for (data <- datas)
            yield Transaction(
              transactionGroupId = group.id,
              issuerId = issuerId getOrElse user.id,
              beneficiaryAccountCode = data.beneficiaryAccount.code,
              moneyReservoirCode = data.moneyReservoir.code,
              categoryCode = data.category.code,
              description = data.description,
              flowInCents = data.flow.cents,
              detailDescription = data.detailDescription,
              tags = data.tags,
              attachments = state.attachments,
              createdDate = group.createdDate,
              transactionDate = data.transactionDate,
              consumedDate = data.consumedDate,
            )
        }

        val action = props.operationMeta match {
          case OperationMeta.AddNew =>
            AppActions.AddTransactionGroup(transactionsWithoutIdProvider = transactionsWithoutIdProvider(_))
          case OperationMeta.Edit(group, transactions) =>
            AppActions.UpdateTransactionGroup(
              transactionGroupWithId = group,
              transactionsWithoutId = transactionsWithoutIdProvider(group, Some(transactions.head.issuerId)),
            )
        }

        dispatcher.dispatch(action)
      }

      $.modState(state =>
        logExceptions {
          var newState = state.copy(showErrorMessages = true)

          val maybeDatas = for (panelIndex <- state.panelIndices) yield panelRef(panelIndex).apply().data
          if (maybeDatas forall (_.isDefined)) {
            val datas = maybeDatas map (_.get)

            getErrorMessage(datas, state) match {
              case Some(errorMessage) =>
                newState = newState.copy(globalErrorMessage = Some(errorMessage))

              case None =>
                submitValid(datas, state)
                if (redirectOnSuccess) {
                  props.router.setPage(PopupEditorPage.getParentPage(props.router))
                } else {
                  uploadGeneration += 1
                  newState = newState.copy(
                    showErrorMessages = false,
                    globalErrorMessage = None,
                    attachments = Seq(),
                    attachmentsPendingUpload = Seq(),
                  )
                  initialFormValues = Some(currentFormValues(newState))
                }
            }
          }

          newState
        }
      ).runNow()
    }

    private def onDelete: Callback = LogExceptionsCallback {
      val props = $.props.runNow()

      props.operationMeta match {
        case OperationMeta.AddNew => throw new AssertionError("Should never happen")
        case OperationMeta.Edit(group, transactions) =>
          dispatcher.dispatch(AppActions.RemoveTransactionGroup(transactionGroupWithId = group))
          props.router.setPage(PopupEditorPage.getParentPage(props.router))
      }
    }
    private def onCopy(implicit router: RouterContext): Callback = LogExceptionsCallback {
      val props = $.props.runNow()

      props.operationMeta match {
        case OperationMeta.AddNew => throw new AssertionError("Should never happen")
        case OperationMeta.Edit(group, transactions) =>
          props.router.setPage(AppPages.NewTransactionGroupFromCopy(transactionGroupId = group.id))
      }
    }

    private def hasUnsavedChanges: Boolean = {
      initialFormValues.exists(_ != currentFormValues($.state.runNow()))
    }

    private def currentFormValues(state: State): FormValues = {
      val panelValues = for (panelIndex <- state.panelIndices) yield {
        val panel = panelRef(panelIndex).apply()
        PanelValues(
          rawTransactionDate = panel.rawTransactionDate.valueOrDefault,
          rawConsumedDate = panel.rawConsumedDate.valueOrDefault,
          moneyReservoir = panel.moneyReservoir.value,
          beneficiaryAccount = panel.beneficiaryAccount.value,
          category = panel.category.value,
          description = panel.description.valueOrDefault,
          flow = panel.flowValueOrDefault,
          detailDescription = panel.detailDescription.valueOrDefault,
          tags = panel.tags.value,
          data = panel.data,
        )
      }
      FormValues(
        panels = panelValues,
        attachments = state.attachments,
        hasPendingUploads = state.attachmentsPendingUpload.nonEmpty,
      )
    }
  }

  // **************** Private inner types ****************//
  protected sealed trait OperationMeta
  protected object OperationMeta {
    case object AddNew extends OperationMeta
    case class Edit(group: TransactionGroup, transactions: Seq[Transaction]) extends OperationMeta
  }

  private case class FormValues(
      panels: Seq[PanelValues],
      attachments: Seq[Attachment],
      hasPendingUploads: Boolean,
  )
  private case class PanelValues(
      rawTransactionDate: String,
      rawConsumedDate: String,
      moneyReservoir: Option[MoneyReservoir],
      beneficiaryAccount: Option[Account],
      category: Option[Category],
      description: String,
      flow: DatedMoney,
      detailDescription: String,
      tags: Option[Seq[String]],
      data: Option[transactionPanel.Data],
  )
}
