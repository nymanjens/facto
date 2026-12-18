package hydro.jsfacades

import hydro.common.JsLoggingUtils.LogExceptionsCallback
import japgolly.scalajs.react._
import japgolly.scalajs.react.vdom.html_<^._
import org.scalajs.dom.ext.KeyCode

import scala.collection.immutable.Seq

/** Pure Scala.js tag input preserving the react-tag-input v4 API and ReactTags__* DOM/CSS contract. */
object ReactTagInput {

  // **************** API ****************//
  def apply(
      tags: Seq[String] = Seq(),
      suggestions: Seq[String],
      handleAddition: String => Unit,
      handleDelete: DeleteHandler,
      handleDrag: DragHandler,
      delimiters: Seq[Int] = Seq(KeyCode.Enter, KeyCode.Tab),
      minQueryLength: Int = 2,
      classNames: Map[String, String] = Map(),
      autoFocus: Boolean = false,
  ): VdomElement = {
    component(
      Props(
        tags = tags,
        suggestions = suggestions,
        handleAddition = handleAddition,
        handleDelete = handleDelete,
        handleDrag = handleDrag,
        delimiters = delimiters,
        minQueryLength = minQueryLength,
        classNames = classNames,
        autoFocus = autoFocus,
      )
    )
  }

  // **************** Public inner types ****************//
  trait DeleteHandler {
    def onDeleted(pos: Int, tag: String): Unit
  }
  trait DragHandler {
    def onDragged(tag: String, currentPos: Int, newPos: Int): Unit
  }

  // **************** Private inner types ****************//
  private case class Props(
      tags: Seq[String],
      suggestions: Seq[String],
      handleAddition: String => Unit,
      handleDelete: DeleteHandler,
      handleDrag: DragHandler,
      delimiters: Seq[Int],
      minQueryLength: Int,
      classNames: Map[String, String],
      autoFocus: Boolean,
  ) {
    def className(key: String, default: String): String =
      classNames.get(key) match {
        case Some(extra) if extra.nonEmpty => s"$default $extra"
        case _                             => default
      }
  }

  private case class State(
      query: String = "",
      isFocused: Boolean = false,
      selectedIndex: Int = -1,
      draggedIndex: Option[Int] = None,
  )

  private final class Backend($ : BackendScope[Props, State]) {

    def render(props: Props, state: State): VdomElement = {
      val filteredSuggestions = matchingSuggestions(props, state.query)
      val showSuggestions =
        state.isFocused && state.query.length >= props.minQueryLength && filteredSuggestions.nonEmpty

      <.div(
        ^.className := props.className("tags", "ReactTags__tags"),
        <.div(
          ^.className := props.className("selected", "ReactTags__selected"),
          props.tags.zipWithIndex.toVdomArray { case (tag, index) =>
            <.span(
              ^.key := s"$index-$tag",
              ^.className := props.className("tag", "ReactTags__tag"),
              ^.draggable := true,
              ^.onDragStart ==> { (_: ReactDragEvent) =>
                LogExceptionsCallback {
                  $.modState(_.copy(draggedIndex = Some(index))).runNow()
                }
              },
              ^.onDragOver ==> { (e: ReactDragEvent) =>
                LogExceptionsCallback {
                  e.preventDefault()
                }
              },
              ^.onDrop ==> { (e: ReactDragEvent) =>
                LogExceptionsCallback {
                  e.preventDefault()
                  $.state.runNow().draggedIndex.foreach { fromIndex =>
                    $.modState(_.copy(draggedIndex = None)).runNow()
                    if (fromIndex != index && fromIndex >= 0 && fromIndex < props.tags.size) {
                      props.handleDrag.onDragged(props.tags(fromIndex), fromIndex, index)
                    }
                  }
                }
              },
              ^.onDragEnd ==> { (_: ReactDragEvent) =>
                LogExceptionsCallback {
                  $.modState(_.copy(draggedIndex = None)).runNow()
                }
              },
              tag,
              <.a(
                ^.className := props.className("remove", "ReactTags__remove"),
                ^.onClick ==> { (e: ReactMouseEvent) =>
                  LogExceptionsCallback {
                    e.preventDefault()
                    props.handleDelete.onDeleted(index, tag)
                  }
                },
                "\u00d7",
              ),
            )
          },
          <.div(
            ^.className := props.className("tagInput", "ReactTags__tagInput"),
            <.input(
              ^.className := props.className("tagInputField", "ReactTags__tagInputField"),
              ^.`type` := "text",
              ^.value := state.query,
              ^.autoFocus := props.autoFocus,
              ^.onChange ==> { (e: ReactEventFromInput) =>
                val newQuery = e.target.value
                LogExceptionsCallback {
                  $.modState(_.copy(query = newQuery, isFocused = true, selectedIndex = -1)).runNow()
                }
              },
              ^.onFocus ==> { (_: ReactFocusEvent) =>
                LogExceptionsCallback {
                  $.modState(_.copy(isFocused = true)).runNow()
                }
              },
              ^.onBlur ==> { (_: ReactFocusEvent) =>
                LogExceptionsCallback {
                  $.modState(_.copy(isFocused = false, selectedIndex = -1)).runNow()
                }
              },
              ^.onKeyDown ==> { (e: ReactKeyboardEvent) =>
                val keyCode = e.keyCode
                LogExceptionsCallback {
                  handleKeyDown(e, keyCode, props, state, filteredSuggestions, showSuggestions)
                }
              },
            ),
            if (showSuggestions) {
              <.div(
                ^.className := props.className("suggestions", "ReactTags__suggestions"),
                <.ul(
                  filteredSuggestions.zipWithIndex.toVdomArray { case (suggestion, index) =>
                    <.li(
                      ^.key := suggestion,
                      ^.className := (
                        if (index == state.selectedIndex)
                          props.className("activeSuggestion", "ReactTags__activeSuggestion")
                        else ""
                      ),
                      ^.onMouseDown ==> { (e: ReactMouseEvent) =>
                        LogExceptionsCallback {
                          e.preventDefault()
                          addTag(suggestion, props)
                        }
                      },
                      renderHighlightedSuggestion(suggestion, state.query),
                    )
                  }
                ),
              )
            } else {
              EmptyVdom
            },
          ),
        ),
      )
    }

    private def handleKeyDown(
        e: ReactKeyboardEvent,
        keyCode: Int,
        props: Props,
        state: State,
        filteredSuggestions: Seq[String],
        showSuggestions: Boolean,
    ): Unit = {
      if (props.delimiters.contains(keyCode)) {
        val candidate =
          if (showSuggestions && state.selectedIndex >= 0 && state.selectedIndex < filteredSuggestions.size) {
            filteredSuggestions(state.selectedIndex)
          } else {
            state.query.trim
          }
        if (candidate.nonEmpty) {
          e.preventDefault()
          addTag(candidate, props)
        } else if (keyCode != KeyCode.Tab) {
          e.preventDefault()
        }
      } else if (keyCode == KeyCode.Backspace && state.query.isEmpty && props.tags.nonEmpty) {
        val lastIndex = props.tags.size - 1
        props.handleDelete.onDeleted(lastIndex, props.tags(lastIndex))
      } else if (keyCode == KeyCode.Escape) {
        $.modState(_.copy(isFocused = false, selectedIndex = -1)).runNow()
      } else if (keyCode == KeyCode.Down && showSuggestions) {
        e.preventDefault()
        val nextIndex =
          if (state.selectedIndex + 1 >= filteredSuggestions.size) 0 else state.selectedIndex + 1
        $.modState(_.copy(selectedIndex = nextIndex)).runNow()
      } else if (keyCode == KeyCode.Up && showSuggestions) {
        e.preventDefault()
        val prevIndex =
          if (state.selectedIndex <= 0) filteredSuggestions.size - 1 else state.selectedIndex - 1
        $.modState(_.copy(selectedIndex = prevIndex)).runNow()
      }
    }

    private def addTag(tag: String, props: Props): Unit = {
      $.modState(_.copy(query = "", selectedIndex = -1)).runNow()
      props.handleAddition(tag)
    }

    private def matchingSuggestions(props: Props, query: String): Seq[String] = {
      val trimmed = query.trim.toLowerCase
      if (trimmed.isEmpty) {
        Seq()
      } else {
        props.suggestions.filter(_.toLowerCase.contains(trimmed))
      }
    }

    private def renderHighlightedSuggestion(suggestion: String, query: String): TagMod = {
      val lowerQuery = query.trim.toLowerCase
      val matchIndex = suggestion.toLowerCase.indexOf(lowerQuery)
      if (lowerQuery.nonEmpty && matchIndex >= 0) {
        val endIndex = matchIndex + lowerQuery.length
        TagMod(
          suggestion.substring(0, matchIndex),
          <.mark(suggestion.substring(matchIndex, endIndex)),
          suggestion.substring(endIndex),
        )
      } else {
        suggestion
      }
    }
  }

  private val component = ScalaComponent
    .builder[Props](getClass.getSimpleName)
    .initialState(State())
    .renderBackend[Backend]
    .build
}
