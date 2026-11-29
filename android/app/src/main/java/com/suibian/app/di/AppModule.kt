package com.suibian.app.di

import android.content.Context
import android.util.Log
import androidx.room.Room
import com.suibian.app.BuildConfig
import com.suibian.app.background.AlarmScheduler
import com.suibian.app.data.api.AccountApi
import com.suibian.app.data.api.AccountSessions
import com.suibian.app.data.api.PlanBackupApi
import com.suibian.app.data.api.SuibianApi
import com.suibian.app.data.db.AppDatabase
import com.suibian.app.data.db.MIGRATION_1_2
import com.suibian.app.data.db.MIGRATION_2_3
import com.suibian.app.data.db.MIGRATION_3_4
import com.suibian.app.data.db.MIGRATION_4_5
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import kotlinx.serialization.json.Json
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import retrofit2.Retrofit
import retrofit2.converter.kotlinx.serialization.asConverterFactory
import java.util.concurrent.TimeUnit
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object AppModule {

    @Provides
    @Singleton
    fun json(): Json = Json { ignoreUnknownKeys = true }

    @Provides
    @Singleton
    fun okHttp(sessions: AccountSessions): OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(40, TimeUnit.SECONDS)
        .callTimeout(45, TimeUnit.SECONDS)
        .retryOnConnectionFailure(false)
        .followRedirects(false)
        .addInterceptor(sessions.interceptor())
        .apply {
            if (BuildConfig.DEBUG) addInterceptor { chain ->
                val request = chain.request()
                val response = chain.proceed(request)
                val path = request.url.encodedPath
                if (path in acceptancePaths) Log.i("SuibianApi", "${request.method} $path HTTP ${response.code}")
                response
            }
        }
        .build()

    @Provides
    @Singleton
    fun retrofit(client: OkHttpClient, json: Json): Retrofit = Retrofit.Builder()
        // 调试包可通过 suibianApiBaseUrl 指定 USB 转发、局域网或联调服务地址。
        .baseUrl(BuildConfig.API_BASE_URL)
        .client(client)
        .addConverterFactory(json.asConverterFactory("application/json".toMediaType()))
        .build()

    @Provides
    @Singleton
    fun suibianApi(retrofit: Retrofit): SuibianApi = retrofit.create(SuibianApi::class.java)

    @Provides
    @Singleton
    fun accountApi(retrofit: Retrofit): AccountApi = retrofit.create(AccountApi::class.java)

    @Provides
    @Singleton
    fun planBackupApi(retrofit: Retrofit, client: OkHttpClient): PlanBackupApi = retrofit.newBuilder()
        // A backup write can be replayed with the same revision and JSON.
        .client(client.newBuilder().retryOnConnectionFailure(true).build())
        .build()
        .create(PlanBackupApi::class.java)

    @Provides
    @Singleton
    fun appDatabase(@ApplicationContext context: Context): AppDatabase =
        Room.databaseBuilder(context, AppDatabase::class.java, "suibian.db")
            .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5)
            .build()

    @Provides
    @Singleton
    fun alarmDao(db: AppDatabase): com.suibian.app.data.db.AlarmDao = db.alarmDao()

    @Provides
    @Singleton
    fun alarmScheduler(
        @ApplicationContext context: Context,
        alarmDao: com.suibian.app.data.db.AlarmDao,
    ): AlarmScheduler = AlarmScheduler(context, alarmDao)

    private val acceptancePaths = setOf(
        "/v1/health", "/v1/auth/login", "/v1/auth/register", "/v1/auth/me", "/v1/auth/logout",
        "/v1/parse", "/v1/simulate", "/v1/refresh", "/v1/replan",
        "/v1/plans/backups", "/v1/plans/backup",
    )
}
