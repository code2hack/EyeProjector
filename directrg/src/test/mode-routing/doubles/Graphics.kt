package android.graphics
class Paint(flags:Int) {
    enum class Style { FILL,STROKE }
    var style=Style.FILL;var strokeWidth=0f;var color=0;var textSize=0f
    enum class Align { CENTER }
    var textAlign=Align.CENTER
    fun ascent() = -textSize * 0.8f
    fun descent() = textSize * 0.2f
    companion object { const val ANTI_ALIAS_FLAG=1 }
}
object Color { const val BLACK=0;const val YELLOW=-256;const val WHITE=-1;const val LTGRAY=-3355444 }
class Canvas {
    val labels=mutableListOf<String>()
    val circles=mutableListOf<Triple<Float,Float,Float>>()
    val labelCenters=mutableListOf<Pair<Float,Float>>()
    fun drawCircle(x:Float,y:Float,radius:Float,paint:Paint) { circles.add(Triple(x,y,radius)) }
    fun drawText(text:String,x:Float,y:Float,paint:Paint) {
        labels.add(text)
        labelCenters.add(x to (y+(paint.ascent()+paint.descent())/2f))
    }
}
