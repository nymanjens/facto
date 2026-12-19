package app.flux.react.uielements.input

import hydro.common.testing.ReactTestWrapper
import app.common.testing.TestModule
import hydro.flux.react.uielements.input.InputBase
import hydro.flux.react.uielements.input.InputBase.Listener
import hydro.flux.react.uielements.input.bootstrap.TextInput
import japgolly.scalajs.react._
import japgolly.scalajs.react.vdom.VdomElement
import utest._

import scala.collection.immutable.Seq
import scala.collection.mutable

object InputWithDefaultFromReferenceTest extends TestSuite {
  implicit private val fake18n = new TestModule().fakeI18n
  private val stringInputWithDefault = InputWithDefaultFromReference.forType[String]

  override def tests = TestSuite {
    val testRef: stringInputWithDefault.Reference = stringInputWithDefault.ref()
    val defaultValueProxy: InputBase.Proxy[String] = new FakeProxy()
    defaultValueProxy.setValue("startvalue")

    "Starts with same value as defaultValueProxy" - {
      val tester = createTestComponent(testRef, defaultValueProxy)

      testRef().valueOrDefault ==> "startvalue"
      tester.showsBoundUntilChange ==> true
    }

    "Starts with non-empty different from defaultValueProxy" - {
      defaultValueProxy.setValue("othervalue")

      val tester = createTestComponent(testRef, defaultValueProxy)

      testRef().valueOrDefault ==> "startvalue"
      tester.showsBoundUntilChange ==> false
    }

    "Updates value if defaultValueProxy changes" - {
      val tester = createTestComponent(testRef, defaultValueProxy)

      defaultValueProxy.setValue("value2")

      testRef().valueOrDefault ==> "value2"
      tester.showsBoundUntilChange ==> true
    }

    "No longer bound if own value changes" - {
      val tester = createTestComponent(testRef, defaultValueProxy)

      testRef().setValue("value2")

      testRef().valueOrDefault ==> "value2"
      tester.showsBoundUntilChange ==> false
    }

    "Binds again if own value changes to defaultValueProxy" - {
      val tester = createTestComponent(testRef, defaultValueProxy)
      testRef().setValue("value2")
      testRef().setValue("startvalue")

      testRef().valueOrDefault ==> "startvalue"
      tester.showsBoundUntilChange ==> true
    }

    "Binds again if defaultValueProxy changes to own value" - {
      val tester = createTestComponent(testRef, defaultValueProxy)
      testRef().setValue("value2")
      defaultValueProxy.setValue("value2")

      testRef().valueOrDefault ==> "value2"
      tester.showsBoundUntilChange ==> true
    }

    "Input name is given name" - {
      val tester = createTestComponent(testRef, defaultValueProxy)
      tester.inputName ==> "dummy-name"
    }

    "Prioritized sources" - {
      val primaryProxy = new FakeProxy()
      val secondaryProxy = new FakeProxy()
      primaryProxy.setValue("2026-01-01")
      secondaryProxy.setValue("2026-01-01")

      "Stays locked to primary source when secondary source changes" - {
        val tester = createMultiSourceTestComponent(
          testRef,
          defaultSources = Seq(
            stringInputWithDefault.DefaultSource("primary", () => primaryProxy),
            stringInputWithDefault.DefaultSource("secondary", () => secondaryProxy),
          ),
          initialValue = "2026-01-01",
        )

        tester.showsBoundUntilChange ==> true

        // Changing secondary source (e.g. transaction 2 Betaaldatum) must not drag input away from primary
        secondaryProxy.setValue("2026-01-02")
        testRef().valueOrDefault ==> "2026-01-01"
        tester.showsBoundUntilChange ==> true

        // Input is still bound to primary source (e.g. transaction 1 Benuttingsdatum)
        primaryProxy.setValue("2026-01-05")
        testRef().valueOrDefault ==> "2026-01-05"
        tester.showsBoundUntilChange ==> true
      }

      "Follows secondary source when not matching primary source" - {
        primaryProxy.setValue("2026-01-01")
        secondaryProxy.setValue("2026-01-10")

        val tester = createMultiSourceTestComponent(
          testRef,
          defaultSources = Seq(
            stringInputWithDefault.DefaultSource("primary", () => primaryProxy),
            stringInputWithDefault.DefaultSource("secondary", () => secondaryProxy),
          ),
          initialValue = "2026-01-10",
        )

        tester.showsBoundUntilChange ==> true

        primaryProxy.setValue("2026-01-02")
        testRef().valueOrDefault ==> "2026-01-10"
        tester.showsBoundUntilChange ==> true

        secondaryProxy.setValue("2026-01-11")
        testRef().valueOrDefault ==> "2026-01-11"
        tester.showsBoundUntilChange ==> true
      }

      "Re-binds to primary source when primary catches up to current value" - {
        primaryProxy.setValue("2026-01-01")
        secondaryProxy.setValue("2026-01-10")

        val tester = createMultiSourceTestComponent(
          testRef,
          defaultSources = Seq(
            stringInputWithDefault.DefaultSource("primary", () => primaryProxy),
            stringInputWithDefault.DefaultSource("secondary", () => secondaryProxy),
          ),
          initialValue = "2026-01-10",
        )

        primaryProxy.setValue("2026-01-10")
        secondaryProxy.setValue("2026-01-12")

        // Now locked to primary, so changing secondary does not move it
        testRef().valueOrDefault ==> "2026-01-10"
        tester.showsBoundUntilChange ==> true
      }
    }

    "Dynamic source switching preserves value and rebinds listeners" - {
      val proxyA = new FakeProxy()
      val proxyB = new FakeProxy()
      proxyA.setValue("alpha")
      proxyB.setValue("beta")

      var updateSources: Seq[stringInputWithDefault.DefaultSource] => Unit = null
      val hostComponent = ScalaComponent
        .builder[Unit]("DynamicHost")
        .initialState(Seq(stringInputWithDefault.DefaultSource("A", () => proxyA)))
        .renderPS { ($, _, sources) =>
          updateSources = newSources => $.setState(newSources).runNow()
          stringInputWithDefault.forSources(
            ref = testRef,
            defaultSources = sources,
            startWithDefault = false,
            delegateRefFactory = TextInput.ref _,
          ) { extraProps =>
            TextInput(
              ref = extraProps.ref,
              name = "dummy-name",
              label = "label",
              defaultValue = "alpha",
              showErrorMessage = false,
              inputClasses = extraProps.inputClasses,
            )
          }
        }
        .build

      val tester = new ComponentTester(hostComponent().vdomElement)

      // Initially bound to proxyA
      testRef().valueOrDefault ==> "alpha"
      tester.showsBoundUntilChange ==> true

      // User enters a custom value
      testRef().setValue("beta")
      testRef().valueOrDefault ==> "beta"
      tester.showsBoundUntilChange ==> false

      // Switch to None (like becoming the first panel): value is preserved and proxyA no longer updates it
      updateSources(Seq())
      testRef().valueOrDefault ==> "beta"
      tester.showsBoundUntilChange ==> false
      proxyA.setValue("alpha-2")
      testRef().valueOrDefault ==> "beta"

      // Switch to proxyB (which has value "beta"): value is preserved and automatically binds to proxyB
      updateSources(Seq(stringInputWithDefault.DefaultSource("B", () => proxyB)))
      testRef().valueOrDefault ==> "beta"
      tester.showsBoundUntilChange ==> true

      proxyB.setValue("beta-2")
      testRef().valueOrDefault ==> "beta-2"
      tester.showsBoundUntilChange ==> true
    }
  }

  private def createTestComponent(
      ref: stringInputWithDefault.Reference,
      proxy: InputBase.Proxy[String],
  ): ComponentTester = {
    new ComponentTester(
      stringInputWithDefault(ref = ref, defaultValueProxy = proxy, delegateRefFactory = TextInput.ref _) {
        extraProps =>
          TextInput(
            ref = extraProps.ref,
            name = "dummy-name",
            label = "label",
            defaultValue = "startvalue",
            showErrorMessage = false,
            inputClasses = extraProps.inputClasses,
          )
      }
    )
  }

  private def createMultiSourceTestComponent(
      ref: stringInputWithDefault.Reference,
      defaultSources: Seq[stringInputWithDefault.DefaultSource],
      initialValue: String,
  ): ComponentTester = {
    new ComponentTester(
      stringInputWithDefault.forSources(
        ref = ref,
        defaultSources = defaultSources,
        delegateRefFactory = TextInput.ref _,
      ) { extraProps =>
        TextInput(
          ref = extraProps.ref,
          name = "dummy-name",
          label = "label",
          defaultValue = initialValue,
          showErrorMessage = false,
          inputClasses = extraProps.inputClasses,
        )
      }
    )
  }

  private final class FakeProxy extends InputBase.Proxy[String] {
    private val listeners: mutable.Buffer[Listener[String]] = mutable.Buffer()
    private var _value: Option[String] = None

    override def value = _value
    override def valueOrDefault: String = _value getOrElse ""
    override def setValue(newValue: String): String = {
      _value = Some(newValue)
      for (listener <- listeners) {
        listener.onChange(newValue, directUserChange = false).runNow()
      }
      newValue
    }
    override def registerListener(listener: Listener[String]): Unit = {
      listeners += listener
    }
    override def deregisterListener(listener: Listener[String]): Unit = {
      listeners -= listener
    }
  }

  private final class ComponentTester(unrenderedComponent: VdomElement) {
    private val wrappedComponent = ReactTestWrapper.renderComponent(unrenderedComponent)

    def showsBoundUntilChange: Boolean = {
      wrappedComponent.child(tagName = "input").classes contains "bound-until-change"
    }

    def inputName: String = {
      wrappedComponent.child(tagName = "input").attribute("name")
    }
  }
}
