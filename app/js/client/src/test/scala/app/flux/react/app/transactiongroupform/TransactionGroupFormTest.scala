package app.flux.react.app.transactiongroupform

import java.time.Month.MARCH

import app.common.money.Currency
import app.common.testing.TestModule
import app.common.testing.TestObjects._
import app.flux.action.AppActions
import app.flux.router.AppPages
import app.flux.stores.AttachmentStore
import app.flux.stores.entries.factories.LiquidationEntriesStoreFactory
import app.flux.stores.entries.factories.TagsStoreFactory
import app.models.accounting.Transaction
import app.models.accounting.TransactionGroup
import app.models.money.JsCurrencyValueManager
import hydro.common.testing.FakeRouterContext
import hydro.flux.router.StandardPages
import hydro.common.time.JavaTimeImplicits._
import hydro.common.time.LocalDateTime
import hydro.common.time.LocalDateTimes.createDateTime
import japgolly.scalajs.react.test.Simulate
import japgolly.scalajs.react.vdom.VdomElement
import org.scalajs.dom
import org.scalajs.dom.raw.HTMLButtonElement
import org.scalajs.dom.raw.HTMLInputElement
import org.scalajs.dom.raw.HTMLOptionElement
import org.scalajs.dom.raw.HTMLSelectElement
import utest._

import scala.async.Async.async
import scala.async.Async.await
import scala.collection.SortedMap
import scala.collection.immutable.Seq
import scala.concurrent.Future
import scala.concurrent.Promise
import scala.scalajs.concurrent.JSExecutionContext.Implicits.queue
import scala.scalajs.js

object TransactionGroupFormTest extends TestSuite {

  private case class ConfirmResult(prompted: Boolean, allowedClose: Boolean)

  override def tests = TestSuite {
    "Create mode" - {
      "Renders panels inside responsive grid and hides close/move buttons for single transaction" - {
        val harness = new TestHarness()
        harness.withMounted(harness.form.forCreate(harness.router)) { mounted =>
          async {
            await(waitTick())

            mounted.hasGrid ==> true
            mounted.transactionPanels.size ==> 1
            mounted.closeButtons.size ==> 0
            mounted.moveLeftButtons.size ==> 0
            mounted.moveRightButtons.size ==> 0
          }
        }
      }

      "Confirms close only when data was entered" - {
        val harness = new TestHarness()
        harness.withMounted(harness.form.forCreate(harness.router)) { mounted =>
          async {
            await(waitTick())

            // No data entered yet -> no confirmation prompt
            confirmEscapeWith(returnValue = false) ==> ConfirmResult(
              prompted = false,
              allowedClose = true,
            )
            beforeUnloadPrevented() ==> false

            // Enter description -> prompts confirmation on Escape and prevents beforeunload
            mounted.setInputValue(mounted.panel(0), "description", "Coffee")
            await(waitTick())
            confirmEscapeWith(returnValue = false) ==> ConfirmResult(
              prompted = true,
              allowedClose = false,
            )
            confirmEscapeWith(returnValue = true) ==> ConfirmResult(prompted = true, allowedClose = true)
            beforeUnloadPrevented() ==> true

            // Highlighting is only active in edit mode
            mounted.inputClasses(mounted.panel(0), "description").contains("value-has-changed") ==> false

            // Clearing entered data back to empty -> no confirmation prompt
            mounted.setInputValue(mounted.panel(0), "description", "")
            await(waitTick())
            confirmEscapeWith(returnValue = false) ==> ConfirmResult(
              prompted = false,
              allowedClose = true,
            )
            beforeUnloadPrevented() ==> false
          }
        }
      }

      "Template mode does not confirm close until user enters or changes data" - {
        val harness = new TestHarness()
        harness.withMounted(harness.form.forTemplate(testTemplate.code, harness.router)) { mounted =>
          async {
            await(waitTick())

            confirmEscapeWith(returnValue = false) ==> ConfirmResult(
              prompted = false,
              allowedClose = true,
            )

            mounted.setInputValue(mounted.panel(0), "flow", "12.50")
            await(waitTick())
            confirmEscapeWith(returnValue = false) ==> ConfirmResult(
              prompted = true,
              allowedClose = false,
            )
          }
        }
      }

      "Allows closing first transaction when multiple exist and preserves second panel data" - {
        val harness = new TestHarness()
        harness.withMounted(harness.form.forCreate(harness.router)) { mounted =>
          async {
            await(waitTick())

            mounted.setInputValue(mounted.panel(0), "description", "First item")
            mounted.setInputValue(mounted.panel(0), "flow", "10.00")
            await(waitTick())

            mounted.clickAddTransaction()
            await(waitTick())

            mounted.transactionPanels.size ==> 2
            mounted.closeButtons.size ==> 2

            mounted.setInputValue(mounted.panel(1), "description", "Second item")
            mounted.setInputValue(mounted.panel(1), "flow", "25.00")
            await(waitTick())

            // Close the first transaction
            mounted.clickClose(panelIndex = 0)
            await(waitTick())

            mounted.transactionPanels.size ==> 1
            mounted.closeButtons.size ==> 0
            mounted.moveLeftButtons.size ==> 0
            mounted.inputValue(mounted.panel(0), "description") ==> "Second item"
            mounted.inputValue(mounted.panel(0), "flow") ==> "25.00"
            mounted.inputClasses(mounted.panel(0), "description").contains("bound-until-change") ==> false
          }
        }
      }

      "Move buttons reorder transactions while preserving values" - {
        val harness = new TestHarness()
        harness.withMounted(harness.form.forCreate(harness.router)) { mounted =>
          async {
            await(waitTick())

            mounted.setInputValue(mounted.panel(0), "description", "Alpha")
            mounted.clickAddTransaction()
            await(waitTick())

            mounted.setInputValue(mounted.panel(1), "description", "Beta")
            await(waitTick())

            mounted.moveLeftButtons.size ==> 2
            mounted.moveRightButtons.size ==> 2
            mounted.moveLeftButtons(0).disabled ==> true
            mounted.moveRightButtons(0).disabled ==> false
            mounted.moveLeftButtons(1).disabled ==> false
            mounted.moveRightButtons(1).disabled ==> true

            // Move first panel to the right
            Simulate.click(mounted.moveRightButtons(0))
            await(waitTick())

            mounted.inputValue(mounted.panel(0), "description") ==> "Beta"
            mounted.inputValue(mounted.panel(1), "description") ==> "Alpha"

            // Move second panel back to the left
            Simulate.click(mounted.moveLeftButtons(1))
            await(waitTick())

            mounted.inputValue(mounted.panel(0), "description") ==> "Alpha"
            mounted.inputValue(mounted.panel(1), "description") ==> "Beta"
          }
        }
      }

      "Changing Betaaldatum on second transaction keeps Benuttingsdatum linked to first transaction" - {
        val harness = new TestHarness()
        harness.testModule.fakeClock.setNow(createDateTime(2026, MARCH, 15))
        harness.withMounted(harness.form.forCreate(harness.router)) { mounted =>
          async {
            await(waitTick())

            mounted.clickAddTransaction()
            await(waitTick())

            mounted.inputValue(mounted.panel(0), "transaction-date") ==> "2026-03-15"
            mounted.inputValue(mounted.panel(0), "date-consumed") ==> "2026-03-15"
            mounted.inputValue(mounted.panel(1), "transaction-date") ==> "2026-03-15"
            mounted.inputValue(mounted.panel(1), "date-consumed") ==> "2026-03-15"
            mounted.inputClasses(mounted.panel(1), "date-consumed").contains("bound-until-change") ==> true

            // Change Betaaldatum on second transaction
            mounted.setInputValue(mounted.panel(1), "transaction-date", "2026-03-10")
            await(waitTick())

            // Benuttingsdatum on second transaction must NOT follow its own Betaaldatum
            mounted.inputValue(mounted.panel(1), "transaction-date") ==> "2026-03-10"
            mounted.inputValue(mounted.panel(1), "date-consumed") ==> "2026-03-15"
            mounted.inputClasses(mounted.panel(1), "date-consumed").contains("bound-until-change") ==> true

            // Changing first transaction's Benuttingsdatum still updates second transaction's Benuttingsdatum
            mounted.setInputValue(mounted.panel(0), "date-consumed", "2026-03-20")
            await(waitTick())

            mounted.inputValue(mounted.panel(1), "date-consumed") ==> "2026-03-20"
            mounted.inputClasses(mounted.panel(1), "date-consumed").contains("bound-until-change") ==> true
          }
        }
      }
    }

    "Edit mode" - {
      "Highlights changed fields and added panels and confirms close on any change" - {
        val harness = new TestHarness()
        val group = TransactionGroup(createdDate = testDate, idOption = Some(501L))
        val tx1 = createTransaction(
          id = 601L,
          groupId = group.id,
          reservoir = testReservoirCashA,
          beneficiary = testAccountA,
          category = testCategoryA,
          description = "Original 1",
          flow = -10.0,
          detailDescription = "Details 1",
          tags = Seq("tag1"),
        )
        val tx2 = createTransaction(
          id = 602L,
          groupId = group.id,
          reservoir = testReservoirCashA,
          beneficiary = testAccountA,
          category = testCategoryA,
          description = "Original 2",
          flow = -20.0,
          detailDescription = "Details 2",
          tags = Seq("tag2"),
        )
        harness.testModule.fakeEntityAccess.addRemotelyAddedEntities(Seq(testUserA))
        harness.testModule.fakeEntityAccess.addRemotelyAddedEntities(Seq(group))
        harness.testModule.fakeEntityAccess.addRemotelyAddedEntities(Seq(tx1, tx2))

        harness.withMounted(harness.form.forEdit(group.id, harness.router)) { mounted =>
          async {
            await(waitTick())
            await(waitTick())

            mounted.transactionPanels.size ==> 2

            // Initially no field is highlighted and no close confirmation is triggered
            mounted.changedElements.size ==> 0
            confirmEscapeWith(returnValue = false) ==> ConfirmResult(
              prompted = false,
              allowedClose = true,
            )
            beforeUnloadPrevented() ==> false

            // Edit description on first panel -> highlighted and close confirms
            mounted.setInputValue(mounted.panel(0), "description", "Updated 1")
            await(waitTick())
            mounted.inputClasses(mounted.panel(0), "description").contains("value-has-changed") ==> true
            mounted.inputClasses(mounted.panel(0), "flow").contains("value-has-changed") ==> false
            confirmEscapeWith(returnValue = false) ==> ConfirmResult(
              prompted = true,
              allowedClose = false,
            )
            beforeUnloadPrevented() ==> true

            // Revert description back to original -> highlight clears and close does not confirm
            mounted.setInputValue(mounted.panel(0), "description", "Original 1")
            await(waitTick())
            mounted.inputClasses(mounted.panel(0), "description").contains("value-has-changed") ==> false
            confirmEscapeWith(returnValue = false) ==> ConfirmResult(
              prompted = false,
              allowedClose = true,
            )
            beforeUnloadPrevented() ==> false

            // Reorder panels -> close confirms (order changed); moving back clears dirty state
            Simulate.click(mounted.moveRightButtons(0))
            await(waitTick())
            confirmEscapeWith(returnValue = false) ==> ConfirmResult(
              prompted = true,
              allowedClose = false,
            )

            Simulate.click(mounted.moveLeftButtons(1))
            await(waitTick())
            confirmEscapeWith(returnValue = false) ==> ConfirmResult(
              prompted = false,
              allowedClose = true,
            )

            // Adding a new transaction in edit mode marks it with .transaction-panel-added and confirms close
            mounted.clickAddTransaction()
            await(waitTick())
            mounted.transactionPanels.size ==> 3
            mounted.panel(2).getAttribute("class").contains("transaction-panel-added") ==> true
            confirmEscapeWith(returnValue = false) ==> ConfirmResult(
              prompted = true,
              allowedClose = false,
            )

            // Clearing flow on an original panel immediately highlights flow as changed
            mounted.setInputValue(mounted.panel(0), "flow", "")
            await(waitTick())
            mounted.inputClasses(mounted.panel(0), "flow").contains("value-has-changed") ==> true
          }
        }
      }

      "Zero-sum group opens cleanly with no false changed highlights and closing first keeps second unchanged" - {
        val harness = new TestHarness()
        val group = TransactionGroup(createdDate = testDate, idOption = Some(502L))
        val tx1 = createTransaction(
          id = 603L,
          groupId = group.id,
          reservoir = testReservoirCashA,
          beneficiary = testAccountA,
          category = testCategoryA,
          description = "Transfer out",
          flow = -15.0,
          detailDescription = "",
          tags = Seq(),
        )
        val tx2 = createTransaction(
          id = 604L,
          groupId = group.id,
          reservoir = testReservoirCardA,
          beneficiary = testAccountA,
          category = testCategoryA,
          description = "Transfer in",
          flow = 15.0,
          detailDescription = "",
          tags = Seq(),
        )
        harness.testModule.fakeEntityAccess.addRemotelyAddedEntities(Seq(testUserA))
        harness.testModule.fakeEntityAccess.addRemotelyAddedEntities(Seq(group))
        harness.testModule.fakeEntityAccess.addRemotelyAddedEntities(Seq(tx1, tx2))

        harness.withMounted(harness.form.forEdit(group.id, harness.router)) { mounted =>
          async {
            await(waitTick())
            await(waitTick())

            mounted.transactionPanels.size ==> 2
            mounted.changedElements.size ==> 0
            confirmEscapeWith(returnValue = false) ==> ConfirmResult(
              prompted = false,
              allowedClose = true,
            )

            // Closing the first transaction confirms close (group changed), while remaining panel
            // compares against its own original transaction (tx2) and does not falsely highlight fields
            mounted.clickClose(panelIndex = 0)
            await(waitTick())
            mounted.transactionPanels.size ==> 1
            mounted.inputValue(mounted.panel(0), "description") ==> "Transfer in"
            mounted.inputValue(mounted.panel(0), "flow") ==> "15.00"
            mounted.changedElements.size ==> 0
            confirmEscapeWith(returnValue = false) ==> ConfirmResult(
              prompted = true,
              allowedClose = false,
            )
          }
        }
      }
    }

    "Bug fixes" - {
      "Loads description autocomplete suggestions on initial mount without editing other fields" - {
        val harness = new TestHarness()
        val pastTx = createTransaction(
          id = 701L,
          groupId = 700L,
          reservoir = testReservoirCashA,
          beneficiary = testAccountA,
          category = testCategoryA,
          description = "Supermarket weekly run",
          flow = -42.0,
        )
        harness.testModule.fakeEntityAccess.addRemotelyAddedEntities(Seq(pastTx))

        harness.withMounted(harness.form.forCreate(harness.router)) { mounted =>
          async {
            await(waitTick())
            await(waitTick())

            val descInput = mounted.inputElement(mounted.panel(0), "description")
            Simulate.focus(descInput)
            mounted.setInputValue(mounted.panel(0), "description", "Super")
            await(waitTick())

            mounted.suggestionTexts(mounted.panel(0)) ==> Seq("Supermarket weekly run")
          }
        }
      }

      "Keeps original hidden money reservoir selectable after switching away in edit mode" - {
        val harness = new TestHarness()
        val group = TransactionGroup(createdDate = testDate, idOption = Some(710L))
        val tx = createTransaction(
          id = 711L,
          groupId = group.id,
          reservoir = testReservoirHidden,
          beneficiary = testAccountA,
          category = testCategoryA,
          description = "Old hidden reservoir tx",
          flow = -12.0,
        )
        harness.testModule.fakeEntityAccess.addRemotelyAddedEntities(Seq(testUserA))
        harness.testModule.fakeEntityAccess.addRemotelyAddedEntities(Seq(group))
        harness.testModule.fakeEntityAccess.addRemotelyAddedEntities(Seq(tx))

        harness.withMounted(harness.form.forEdit(group.id, harness.router)) { mounted =>
          async {
            await(waitTick())
            await(waitTick())

            mounted
              .selectOptionValues(mounted.panel(0), "payed-with-to")
              .contains(testReservoirHidden.code) ==> true

            // Switch to a non-hidden reservoir
            mounted.setSelectValue(mounted.panel(0), "payed-with-to", testReservoirCashA.code)
            await(waitTick())

            // Original hidden reservoir must still be selectable
            mounted
              .selectOptionValues(mounted.panel(0), "payed-with-to")
              .contains(testReservoirHidden.code) ==> true
          }
        }
      }

      "Uses transaction date instead of clock.now for TotalFlowInput foreign currency conversion" - {
        val historicalDate = createDateTime(2020, MARCH, 10)
        val currentDate = createDateTime(2026, MARCH, 15)
        val harness = new TestHarness(
          initialRatioReferenceToForeignCurrency = Map(
            Currency.Gbp -> SortedMap(
              historicalDate -> 2.0,
              currentDate -> 0.5,
            )
          )
        )
        harness.testModule.fakeClock.setNow(currentDate)

        val partial = TransactionGroup.Partial(
          Seq(
            Transaction.Partial.from(
              beneficiary = testAccountA,
              moneyReservoir = testReservoirCashGbp,
              category = testCategoryA,
              description = "Historical GBP tx",
              flowInCents = 1000, // 10.00 GBP at rate 2.0 = 20.00 EUR
              transactionDate = historicalDate,
              consumedDate = historicalDate,
            )
          )
        )

        harness.withMounted(harness.form.forCreate(partial, harness.router)) { mounted =>
          async {
            await(waitTick())

            // TotalFlowInput converts 20.00 EUR back to GBP using historicalDate (rate 2.0 => 10.00 GBP),
            // NOT currentDate (rate 0.5 => 40.00 GBP).
            mounted.totalFlowForeignAddonText.contains("10.00") ==> true
          }
        }
      }

      "Defaults consumedDate to transactionDate when partial omits consumedDate" - {
        val harness = new TestHarness()
        val txDate = createDateTime(2025, MARCH, 5)
        harness.testModule.fakeClock.setNow(createDateTime(2026, MARCH, 15))

        val partial = TransactionGroup.Partial(
          Seq(
            Transaction.Partial.from(
              beneficiary = testAccountA,
              moneyReservoir = testReservoirCashA,
              category = testCategoryA,
              description = "Preloaded tx",
              transactionDate = txDate,
            )
          )
        )

        harness.withMounted(harness.form.forCreate(partial, harness.router)) { mounted =>
          async {
            await(waitTick())

            mounted.inputValue(mounted.panel(0), "transaction-date") ==> "2025-03-05"
            mounted.inputValue(mounted.panel(0), "date-consumed") ==> "2025-03-05"
          }
        }
      }
    }

    "Keyboard shortcuts" - {
      "Ctrl+Enter submits transaction group from textarea, tag input, select, and total flow input" - {
        def assertCtrlEnterSubmitsFrom(targetSelector: MountedForm => dom.raw.Element): Future[Unit] = {
          val harness = new TestHarness()
          harness.router.allowNavigationTo(StandardPages.UserProfile)
          harness.withMounted(harness.form.forCreate(harness.router)) { mounted =>
            async {
              await(waitTick())

              mounted.setInputValue(mounted.panel(0), "description", "Lunch")
              mounted.setInputValue(mounted.panel(0), "flow", "14.50")
              await(waitTick())

              val target = targetSelector(mounted)
              // Plain Enter in the target should not trigger the Ctrl+Enter handler
              dispatchEnter(target, ctrlKey = false)
              await(waitTick())
              harness.testModule.fakeDispatcher.dispatchedActions.size ==> 0

              // Ctrl+Enter submits and prevents default / propagation
              val ctrlEnter = dispatchEnter(target, ctrlKey = true)
              await(waitTick())
              ctrlEnter.defaultPrevented ==> true
              harness.testModule.fakeDispatcher.dispatchedActions.size ==> 1
              harness.testModule.fakeDispatcher.dispatchedActions.head
                .isInstanceOf[AppActions.AddTransactionGroup] ==> true
            }
          }
        }

        async {
          await(assertCtrlEnterSubmitsFrom(_.queryElement(0, "textarea")))
          await(assertCtrlEnterSubmitsFrom(_.queryElement(0, ".ReactTags__tagInputField")))
          await(assertCtrlEnterSubmitsFrom(m => m.selectElement(m.panel(0), "category")))
          await(assertCtrlEnterSubmitsFrom(_.queryContainerElement(".total-flow-form input")))
        }
      }

      "Ctrl+Enter validates and does not submit when required fields are missing" - {
        val harness = new TestHarness()
        harness.withMounted(harness.form.forCreate(harness.router)) { mounted =>
          async {
            await(waitTick())

            val ctrlEnter = dispatchEnter(mounted.queryElement(0, "textarea"), ctrlKey = true)
            ctrlEnter.defaultPrevented ==> true
            harness.testModule.fakeDispatcher.dispatchedActions.size ==> 0
            mounted.hasErrorElements.nonEmpty ==> true
          }
        }
      }
    }
  }

  private def confirmEscapeWith(returnValue: Boolean): ConfirmResult = {
    var wasCalled = false
    var escapedBubbled = false
    val bubbleListener: js.Function1[dom.KeyboardEvent, Unit] = _ => {
      escapedBubbled = true
    }
    val windowDyn = dom.window.asInstanceOf[js.Dynamic]
    val previousConfirm = windowDyn.confirm
    windowDyn.confirm = ((_: String) => {
      wasCalled = true
      returnValue
    }): js.Function1[String, Boolean]
    dom.document.addEventListener("keydown", bubbleListener, useCapture = false)
    try {
      val event = new dom.KeyboardEvent(
        "keydown",
        js.Dynamic
          .literal(key = "Escape", keyCode = 27, bubbles = true, cancelable = true)
          .asInstanceOf[dom.KeyboardEventInit],
      )
      dom.document.body.dispatchEvent(event)
      ConfirmResult(prompted = wasCalled, allowedClose = escapedBubbled && !event.defaultPrevented)
    } finally {
      dom.document.removeEventListener("keydown", bubbleListener, useCapture = false)
      windowDyn.confirm = previousConfirm
    }
  }

  private def beforeUnloadPrevented(): Boolean = {
    val event = js.Dynamic
      .newInstance(dom.window.asInstanceOf[js.Dynamic].Event)(
        "beforeunload",
        js.Dynamic.literal(cancelable = true),
      )
      .asInstanceOf[dom.Event]
    dom.window.dispatchEvent(event)
    event.defaultPrevented
  }

  private def dispatchEnter(target: dom.raw.Element, ctrlKey: Boolean): dom.KeyboardEvent = {
    val event = new dom.KeyboardEvent(
      "keydown",
      js.Dynamic
        .literal(key = "Enter", keyCode = 13, ctrlKey = ctrlKey, bubbles = true, cancelable = true)
        .asInstanceOf[dom.KeyboardEventInit],
    )
    target.dispatchEvent(event)
    event
  }

  private def waitTick(): Future[Unit] = {
    val promise = Promise[Unit]()
    js.timers.setTimeout(25) {
      promise.success(())
    }
    promise.future
  }

  private final class TestHarness(
      initialRatioReferenceToForeignCurrency: Map[Currency, SortedMap[LocalDateTime, Double]] = Map()
  ) {
    val testModule: TestModule = new TestModule() {
      override implicit lazy val currencyValueManager: JsCurrencyValueManager = new JsCurrencyValueManager(
        initialRatioReferenceToForeignCurrency = initialRatioReferenceToForeignCurrency
      )
    }
    import testModule._

    implicit private lazy val tagsStoreFactory: TagsStoreFactory = new TagsStoreFactory
    implicit private lazy val liquidationEntriesStoreFactory: LiquidationEntriesStoreFactory =
      new LiquidationEntriesStoreFactory
    implicit private lazy val attachmentStore: AttachmentStore = new AttachmentStore
    implicit private lazy val transactionPanel: TransactionPanel = new TransactionPanel
    implicit private lazy val addTransactionPanel: AddTransactionPanel = new AddTransactionPanel
    implicit private lazy val totalFlowRestrictionInput: TotalFlowRestrictionInput =
      new TotalFlowRestrictionInput
    implicit private lazy val totalFlowInput: TotalFlowInput = new TotalFlowInput

    val form: TransactionGroupForm = new TransactionGroupForm
    val router: FakeRouterContext = {
      val r = new FakeRouterContext()
      r.setCurrentPage(AppPages.NewTransactionGroup()(r))
      r
    }

    def withMounted[T](element: VdomElement)(body: MountedForm => Future[T]): Future[T] = {
      val container = dom.document.createElement("div")
      dom.document.body.appendChild(container)
      element.renderIntoDOM(container)
      val mounted = new MountedForm(container)
      body(mounted).andThen { case _ =>
        mounted.unmount()
      }
    }
  }

  private final class MountedForm(container: dom.raw.Element) {
    def unmount(): Unit = {
      japgolly.scalajs.react.ReactDOM.unmountComponentAtNode(container)
      if (container.parentNode != null) {
        container.parentNode.removeChild(container)
      }
    }

    def hasGrid: Boolean = container.querySelector(".transaction-panels-grid") != null

    def transactionPanels: Seq[dom.raw.Element] = {
      val nodes = container.querySelectorAll(".transaction-panel-cell:not(.add-transaction-button-holder)")
      (0 until nodes.length).map(i => nodes(i).asInstanceOf[dom.raw.Element])
    }

    def panel(index: Int): dom.raw.Element = transactionPanels(index)

    def closeButtons: Seq[HTMLButtonElement] = queryButtons(".close-transaction-button")
    def moveLeftButtons: Seq[HTMLButtonElement] = queryButtons(".move-transaction-left-button")
    def moveRightButtons: Seq[HTMLButtonElement] = queryButtons(".move-transaction-right-button")

    def changedElements: Seq[dom.raw.Element] = {
      val nodes = container.querySelectorAll(".value-has-changed")
      (0 until nodes.length).map(i => nodes(i).asInstanceOf[dom.raw.Element])
    }

    def clickAddTransaction(): Unit = {
      val button = container.querySelector(".add-transaction-button")
      require(button != null, "Add transaction button not found")
      Simulate.click(button)
    }

    def clickClose(panelIndex: Int): Unit = {
      val button = panel(panelIndex).querySelector(".close-transaction-button")
      require(button != null, s"Close button not found on panel $panelIndex")
      Simulate.click(button)
    }

    def inputElement(panelEl: dom.raw.Element, name: String): HTMLInputElement = {
      val el = panelEl.querySelector(s"""input[name="$name"]""")
      require(el != null, s"Input $name not found")
      el.asInstanceOf[HTMLInputElement]
    }

    def inputValue(panelEl: dom.raw.Element, name: String): String = {
      inputElement(panelEl, name).value
    }

    def inputClasses(panelEl: dom.raw.Element, name: String): Seq[String] = {
      Option(inputElement(panelEl, name).getAttribute("class")).getOrElse("").split(" ").toVector
    }

    def setInputValue(panelEl: dom.raw.Element, name: String, value: String): Unit = {
      val input = inputElement(panelEl, name)
      Simulate.change(input, js.Dynamic.literal(target = js.Dynamic.literal(value = value)))
    }

    def selectElement(panelEl: dom.raw.Element, name: String): HTMLSelectElement = {
      val el = panelEl.querySelector(s"""select[name="$name"]""")
      require(el != null, s"Select $name not found")
      el.asInstanceOf[HTMLSelectElement]
    }

    def selectOptionValues(panelEl: dom.raw.Element, name: String): Seq[String] = {
      val options = selectElement(panelEl, name).querySelectorAll("option")
      (0 until options.length).map(i => options(i).asInstanceOf[HTMLOptionElement].value)
    }

    def setSelectValue(panelEl: dom.raw.Element, name: String, value: String): Unit = {
      val select = selectElement(panelEl, name)
      Simulate.change(select, js.Dynamic.literal(target = js.Dynamic.literal(value = value)))
    }

    def suggestionTexts(panelEl: dom.raw.Element): Seq[String] = {
      val items = panelEl.querySelectorAll(".autosuggest .dropdown-menu li a")
      (0 until items.length).map(i => items(i).textContent)
    }

    def hasErrorElements: Seq[dom.raw.Element] = {
      val nodes = container.querySelectorAll(".has-error")
      (0 until nodes.length).map(i => nodes(i).asInstanceOf[dom.raw.Element])
    }

    def queryElement(panelIndex: Int, selector: String): dom.raw.Element = {
      val el = panel(panelIndex).querySelector(selector)
      require(el != null, s"Element '$selector' not found on panel $panelIndex")
      el
    }

    def queryContainerElement(selector: String): dom.raw.Element = {
      val el = container.querySelector(selector)
      require(el != null, s"Element '$selector' not found")
      el
    }

    def totalFlowForeignAddonText: String = {
      val addons = container.querySelectorAll(".total-flow-form .input-group-addon")
      require(addons.length >= 3, s"Expected foreign currency addon, found ${addons.length} addons")
      addons(addons.length - 1).textContent
    }

    private def queryButtons(selector: String): Seq[HTMLButtonElement] = {
      val nodes = container.querySelectorAll(selector)
      (0 until nodes.length).map(i => nodes(i).asInstanceOf[HTMLButtonElement])
    }
  }
}
