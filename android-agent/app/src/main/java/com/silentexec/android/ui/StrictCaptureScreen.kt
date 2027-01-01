package com.silentexec.android.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/** Owned Activity state only. Never saved in navigation/session history. */
internal sealed interface StrictCapturePage {
    data object Select : StrictCapturePage
    data object Reviewing : StrictCapturePage
    class Review(val label: String, val pkg: String) : StrictCapturePage {
        override fun toString() = "StrictCapturePage.Review(redacted)"
    }
    data object Armed : StrictCapturePage
    data object Away : StrictCapturePage
    data object Returning : StrictCapturePage
    data class Result(val count: Int) : StrictCapturePage
    data class Failed(val profiles: Boolean) : StrictCapturePage
}

@Composable
internal fun StrictCaptureScreen(
    page: StrictCapturePage, ar: Boolean, onReview: (String) -> Unit,
    onStart: () -> Unit, onStop: () -> Unit
) {
    BackHandler(onBack = onStop)
    fun local(en: String, arabic: String) = if (ar) arabic else en
    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(
            modifier = Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)
                .imePadding().verticalScroll(rememberScrollState()).padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Text(local("Read-only screen inspection", "فحص الشاشة للقراءة فقط"),
                style = MaterialTheme.typography.headlineSmall)
            Text(local("No model, taps, typing or automatic app opening. Only a local count of offered controls is returned.",
                "دون نموذج أو ضغط أو كتابة أو فتح تطبيق تلقائي. تُعرض فقط أعداد عناصر التحكم المقترحة محليًا."),
                style = MaterialTheme.typography.bodyMedium)
            when (page) {
                StrictCapturePage.Select -> {
                    var name by remember { mutableStateOf("") }
                    Text(local("Review compares the exact name with installed launcher apps locally. No app inventory is sent or saved.",
                        "تطابق المراجعة الاسم الدقيق مع التطبيقات المثبتة محليًا. لا تُرسل قائمة التطبيقات أو تُحفظ."))
                    OutlinedTextField(
                        value = name,
                        onValueChange = { if (it.length <= 240) name = it },
                        label = { Text(local("Exact app name or package", "اسم التطبيق الدقيق أو اسم الحزمة")) },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true
                    )
                    Button(onClick = { onReview(name) }, enabled = name.isNotBlank(),
                        modifier = Modifier.fillMaxWidth()) {
                        Text(local("Review app", "مراجعة التطبيق"))
                    }
                }
                StrictCapturePage.Reviewing -> Text(local("Checking the selected installed app…", "جارٍ التحقق من التطبيق المثبت…"))
                is StrictCapturePage.Review -> {
                    Text(page.label, style = MaterialTheme.typography.titleLarge)
                    Text(page.pkg, style = MaterialTheme.typography.bodySmall)
                    Text(local("Allow one local inspection of this app? After starting, switch to this app yourself. Both matching screen observations must finish within 30 seconds of Start. Return here within 60 seconds of Start to see the count. Returning before both observations or waiting for expiry stops the attempt. Only one attempt. Multiple or unknown user profiles are unsupported.",
                        "هل تسمح بفحص محلي واحد لهذا التطبيق؟ بعد البدء انتقل بنفسك إلى التطبيق. يجب أن تكتمل قراءتا الشاشة المتطابقتان خلال 30 ثانية من الضغط على بدء الفحص. عد هنا خلال 60 ثانية من بدء الفحص لرؤية العدد. الرجوع قبل اكتمال القراءتين أو انتهاء المهلة يوقف المحاولة. محاولة واحدة فقط. تعدد ملفات المستخدم أو عدم معرفة حالتها غير مدعوم."))
                    Button(onClick = onStart, modifier = Modifier.fillMaxWidth()) {
                        Text(local("Start read-only inspection", "بدء الفحص للقراءة فقط"))
                    }
                }
                StrictCapturePage.Armed -> Text(local("Switch to the selected app yourself now. Both observations must finish within 30 seconds of Start. Return here within 60 seconds of Start. Returning before both observations stops the attempt.",
                    "انتقل بنفسك إلى التطبيق المحدد الآن. يجب أن تكتمل القراءتان خلال 30 ثانية من بدء الفحص. عد هنا خلال 60 ثانية من بدء الفحص. الرجوع قبل اكتمالهما يوقف المحاولة."))
                StrictCapturePage.Away, StrictCapturePage.Returning ->
                    Text(local("Returning to inspection…", "العودة إلى الفحص…"))
                is StrictCapturePage.Result -> {
                    Text(local("Offered controls observed: ${page.count}", "عناصر التحكم المتاحة في الفحص: ${page.count}"),
                        style = MaterialTheme.typography.headlineMedium)
                    Text(local("The selected app was observed in two matching local frames. Its screen may have changed. No model or action ran.",
                        "رُصد التطبيق المحدد في قراءتين محليتين متطابقتين. قد تكون شاشته تغيرت. لم يُشغّل نموذج أو يُنفَّذ إجراء."))
                }
                is StrictCapturePage.Failed -> Text(
                    if (page.profiles) local("Inspection requires one verified associated profile, unlocked. Multiple or unknown profiles are unsupported.",
                        "يتطلب الفحص ملف مستخدم مرتبطًا واحدًا ومفتوح القفل. تعدد الملفات أو عدم معرفة حالتها غير مدعوم.")
                    else local("Inspection was unavailable or stopped. No action ran. Close and retry only after checking the selected app and screen access.",
                        "الفحص غير متاح أو توقف. لم يُنفَّذ إجراء. أغلقه وحاول بعد التحقق من التطبيق المحدد وصلاحية الشاشة.")
                )
            }
            TextButton(onClick = onStop, modifier = Modifier.fillMaxWidth()) {
                Text(if (page is StrictCapturePage.Result || page is StrictCapturePage.Failed)
                    local("Close", "إغلاق") else local("Stop / close", "إيقاف / إغلاق"))
            }
        }
    }
}
