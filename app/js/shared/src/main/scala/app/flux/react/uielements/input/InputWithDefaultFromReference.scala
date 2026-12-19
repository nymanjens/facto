package app.flux.react.uielements.input

import hydro.common.JsLoggingUtils.LogExceptionsCallback
import hydro.common.JsLoggingUtils.logExceptions
import hydro.flux.react.HydroReactComponent
import hydro.flux.react.uielements.input.InputBase
import japgolly.scalajs.react.Ref.ToScalaComponent
import japgolly.scalajs.react._
import japgolly.scalajs.react.internal.Box
import japgolly.scalajs.react.vdom._

import scala.collection.immutable.Seq
import scala.collection.mutable
import scala.concurrent.Future
import scala.reflect.ClassTag
import scala.scalajs.concurrent.JSExecutionContext.Implicits.queue

/**
 * Wrapper component around a given input component that provides one or more prioritized dynamic default
 * value sources for that component.
 *
 * When multiple default sources are provided, they are ordered from highest to lowest priority. The input
 * links to the highest-priority source whose value matches the current input value, and only follows
 * updates from that active source.
 */
class InputWithDefaultFromReference[Value] private () extends HydroReactComponent {

  // **************** API ****************//
  def forSources[DelegateRef <: InputBase.Reference[Value]](
      ref: Reference,
      defaultSources: Seq[DefaultSource],
      startWithDefault: Boolean = false,
      directUserChangeOnly: Boolean = false,
      delegateRefFactory: () => DelegateRef,
  )(inputElementFactory: InputElementExtraProps[DelegateRef] => VdomElement): VdomElement = {
    ref.mutableRef
      .component(
        TypedProps(
          delegateRefFactory = delegateRefFactory,
          defaultSources = defaultSources,
          startWithDefault = startWithDefault,
          inputElementFactory = inputElementFactory,
          directUserChangeOnly = directUserChangeOnly,
        )
      )
      .vdomElement
  }

  def forOption[DelegateRef <: InputBase.Reference[Value]](
      ref: Reference,
      defaultValueProxy: Option[() => InputBase.Proxy[Value]],
      startWithDefault: Boolean = false,
      directUserChangeOnly: Boolean = false,
      delegateRefFactory: () => DelegateRef,
  )(inputElementFactory: InputElementExtraProps[DelegateRef] => VdomElement): VdomElement = {
    forSources(
      ref = ref,
      defaultSources = defaultValueProxy
        .map(factory => DefaultSource(key = "option-default", proxyFactory = factory))
        .toVector,
      startWithDefault = startWithDefault,
      directUserChangeOnly = directUserChangeOnly,
      delegateRefFactory = delegateRefFactory,
    )(inputElementFactory)
  }

  def apply[DelegateRef <: InputBase.Reference[Value]](
      ref: Reference,
      defaultValueProxy: => InputBase.Proxy[Value],
      startWithDefault: Boolean = false,
      directUserChangeOnly: Boolean = false,
      delegateRefFactory: () => DelegateRef,
  )(inputElementFactory: InputElementExtraProps[DelegateRef] => VdomElement): VdomElement = {
    forSources(
      ref = ref,
      defaultSources = Seq(DefaultSource(key = "single-default", proxyFactory = () => defaultValueProxy)),
      startWithDefault = startWithDefault,
      delegateRefFactory = delegateRefFactory,
      directUserChangeOnly = directUserChangeOnly,
    )(inputElementFactory)
  }

  def ref(): Reference = new Reference(Ref.toScalaComponent(component))

  // **************** Public inner types ****************//
  case class DefaultSource(
      key: Any,
      proxyFactory: () => InputBase.Proxy[Value],
  )

  case class InputElementExtraProps[DelegateRef <: InputBase.Reference[Value]](
      ref: DelegateRef,
      inputClasses: Seq[String],
  )

  final class Reference private[InputWithDefaultFromReference] (
      private[InputWithDefaultFromReference] val mutableRef: ThisMutableRef
  ) extends InputBase.Reference[Value] {
    override def apply() = {
      mutableRef.get.asCallback.runNow() map (_.backend.delegateRef()) getOrElse InputBase.Proxy.nullObject()
    }
  }

  // **************** Implementation of HydroReactComponent methods ****************//
  override protected val config = ComponentConfig(
    backendConstructor = new Backend(_),
    initialState = State(isConnected = false),
    componentName = "InputWithDefaultFromReference",
  )

  // **************** Implementation of HydroReactComponent types ****************//
  private type ThisCtorSummoner = CtorType.Summoner.Aux[Box[Props], Children.None, CtorType.Props]
  private type ThisMutableRef = ToScalaComponent[Props, State, Backend, ThisCtorSummoner#CT]

  protected type Props = TypedProps[_ <: InputBase.Reference[Value]]

  protected case class TypedProps[DelegateRef <: InputBase.Reference[Value]](
      delegateRefFactory: () => DelegateRef,
      defaultSources: Seq[DefaultSource],
      startWithDefault: Boolean,
      inputElementFactory: InputElementExtraProps[DelegateRef] => VdomElement,
      directUserChangeOnly: Boolean,
  )

  protected case class State(isConnected: Boolean)

  private final class RegisteredSource(
      val proxyFactory: () => InputBase.Proxy[Value],
      val listener: InputBase.Listener[Value],
      var currentValue: Value,
  )

  protected final class Backend(val $ : BackendScope[Props, State])
      extends BackendBase($)
      with DidMount
      with DidUpdate
      with WillUnmount {
    private var currentInputValue: Value = null.asInstanceOf[Value]
    private var registeredSources: Seq[RegisteredSource] = Seq()
    private var activeSourceIndex: Option[Int] = None
    private var lastSetIsConnected: Boolean = false
    private var isMounted: Boolean = false
    private[InputWithDefaultFromReference] lazy val delegateRef = $.props.runNow().delegateRefFactory()

    override def didMount(props: Props, state: State): Callback = LogExceptionsCallback {
      isMounted = true
      delegateRef().registerListener(InputValueListener)
      registerSources(props.defaultSources)

      if (props.startWithDefault && registeredSources.nonEmpty) {
        val primaryDefaultValue = registeredSources.head.currentValue
        currentInputValue = delegateRef().setValue(primaryDefaultValue)
        updateActiveSourceIndex()
        val callSucceeded = currentInputValue == primaryDefaultValue

        if (!callSucceeded) {
          // Try again at a later time. This can happen if there are inputs dependent on each other's value.
          Future {
            if (isMounted && registeredSources.nonEmpty) {
              val retryDefaultValue = registeredSources.head.currentValue
              currentInputValue = delegateRef().setValue(retryDefaultValue)
              updateActiveSourceIndex()
            }
          }
        }
      } else {
        currentInputValue = delegateRef().valueOrDefault
        updateActiveSourceIndex()
      }
    }

    override def didUpdate(
        prevProps: Props,
        currentProps: Props,
        prevState: State,
        currentState: State,
    ): Callback = LogExceptionsCallback {
      if (prevProps.defaultSources.map(_.key) != currentProps.defaultSources.map(_.key)) {
        deregisterSources()
        registerSources(currentProps.defaultSources)
        currentInputValue = delegateRef().valueOrDefault
        updateActiveSourceIndex()
      }
    }

    override def willUnmount(props: Props, state: State): Callback = LogExceptionsCallback {
      isMounted = false
      delegateRef().deregisterListener(InputValueListener)
      deregisterSources()
    }

    override def render(props: Props, state: State) = logExceptions {
      def renderInternal[DelegateRef <: InputBase.Reference[Value]](props: TypedProps[DelegateRef]) = {
        val inputClasses = if (state.isConnected) Seq("bound-until-change") else Seq()
        props.inputElementFactory(
          InputElementExtraProps(delegateRef.asInstanceOf[DelegateRef], inputClasses)
        )
      }
      renderInternal(props)
    }

    private def registerSources(sources: Seq[DefaultSource]): Unit = {
      registeredSources = for ((source, index) <- sources.zipWithIndex) yield {
        val listener = createSourceListener(index)
        val proxy = source.proxyFactory()
        proxy.registerListener(listener)
        new RegisteredSource(
          proxyFactory = source.proxyFactory,
          listener = listener,
          currentValue = proxy.valueOrDefault,
        )
      }
    }

    private def deregisterSources(): Unit = {
      for (registered <- registeredSources) {
        registered.proxyFactory().deregisterListener(registered.listener)
      }
      registeredSources = Seq()
      activeSourceIndex = None
    }

    private def updateActiveSourceIndex(): Unit = {
      activeSourceIndex = registeredSources.indexWhere(_.currentValue == currentInputValue) match {
        case -1  => None
        case idx => Some(idx)
      }
      val isConnected = activeSourceIndex.isDefined
      if (lastSetIsConnected != isConnected) {
        lastSetIsConnected = isConnected
        $.setState(State(isConnected = isConnected)).runNow()
      }
    }

    private object InputValueListener extends InputBase.Listener[Value] {
      override def onChange(newInputValue: Value, directUserChange: Boolean) = LogExceptionsCallback {
        currentInputValue = newInputValue
        updateActiveSourceIndex()
      }
    }

    private def createSourceListener(sourceIndex: Int): InputBase.Listener[Value] =
      new InputBase.Listener[Value] {
        override def onChange(newDefaultValue: Value, directUserChange: Boolean) = LogExceptionsCallback {
          if (sourceIndex < registeredSources.size) {
            val wasActiveSource = activeSourceIndex.contains(sourceIndex)
            registeredSources(sourceIndex).currentValue = newDefaultValue

            if (wasActiveSource && (directUserChange || ! $.props.runNow().directUserChangeOnly)) {
              currentInputValue = delegateRef().setValue(newDefaultValue)
            }
            updateActiveSourceIndex()
          }
        }
      }
  }
}

object InputWithDefaultFromReference {
  private val typeToInstance: mutable.Map[Class[_], InputWithDefaultFromReference[_]] = mutable.Map()

  def forType[Value: ClassTag]: InputWithDefaultFromReference[Value] = {
    val clazz = implicitly[ClassTag[Value]].runtimeClass
    if (!(typeToInstance contains clazz)) {
      typeToInstance.put(clazz, new InputWithDefaultFromReference[Value]())
    }
    typeToInstance(clazz).asInstanceOf[InputWithDefaultFromReference[Value]]
  }
}
